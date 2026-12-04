import re
import contextlib
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import configure

from configure import alertmanager_config


class ProfilingDiscordTest(unittest.TestCase):
    def test_generated_scrapes_keep_environment_and_cluster_labels(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {
            "MONITORING_PASSWORD": "x" * 32,
            "MYSQL_EXPORTER_USER": "monitoring",
            "MYSQL_EXPORTER_PASSWORD": "test-only",
            "PROFILING_MONITORING_ENABLED": "true",
            "RABBITMQ_METRICS_TARGET": "rabbitmq:15692",
            "MONITORING_ENVIRONMENT": "staging",
            "MONITORING_CLUSTER": "gift-staging",
        }, clear=True), patch.object(configure, "__file__", str(Path(directory) / "configure.py")):
            with contextlib.redirect_stdout(io.StringIO()):
                configure.configure()
            config = json.loads((Path(directory) / "runtime.tmp/prometheus.yml").read_text())
            for job in config["scrape_configs"]:
                for group in job.get("static_configs", []):
                    self.assertEqual(group["labels"], {
                        "environment": "staging", "cluster": "gift-staging",
                    })

    def test_discord_is_disabled_without_webhook_configuration(self):
        config = alertmanager_config("http://localhost:19093/alerts", False)
        self.assertNotIn("routes", config["route"])
        self.assertEqual(
            [receiver["name"] for receiver in config["receivers"]],
            ["local-verification"],
        )

    def test_profiling_route_preserves_payment_route_and_secret_file(self):
        config = alertmanager_config("http://localhost:19093/alerts", True)
        routes = config["route"]["routes"]
        self.assertEqual(routes[0]["receiver"], "be-error-discord")
        self.assertIn('component="payment-rabbitmq"', routes[0]["matchers"])
        self.assertIn(
            'alertname=~"PaymentRabbitDLQ.*|PaymentRabbitDeliveryLimitExceeded|PaymentRabbitQueueDepth.*"',
            routes[0]["matchers"],
        )
        route = next(item for item in routes if item["receiver"] == "profiling-discord")
        self.assertIn('component="profiling"', route["matchers"])
        self.assertEqual(route["group_by"], ["alertname", "environment", "cluster", "vhost", "queue"])
        self.assertEqual((route["group_wait"], route["group_interval"], route["repeat_interval"]),
                         ("10s", "1m", "4h"))
        matcher = next(item for item in route["matchers"] if item.startswith("alertname=~"))
        pattern = matcher.split('"')[1]
        for name in ("ProfilingRequestQueueFull", "ProfilingResultQueueFull",
                     "ProfilingDeadLetterBacklog", "ProfilingPublishPaused",
                     "ProfilingResultConsumerManualRecoveryRequired"):
            self.assertIsNotNone(re.fullmatch(pattern, name))
        self.assertIsNone(re.fullmatch(pattern, "PaymentRabbitQueueDepthHigh"))
        receiver = next(item for item in config["receivers"] if item["name"] == "profiling-discord")
        discord = receiver["discord_configs"][0]
        self.assertTrue(discord["send_resolved"])
        self.assertEqual(discord["webhook_url_file"], "/etc/alertmanager/discord-webhook")
        self.assertNotIn("webhook_url", discord)
        self.assertIn('eq .Status "resolved"', discord["message"])

    def test_full_queue_only_inhibits_related_backlog_alerts(self):
        rule = alertmanager_config("http://localhost:19093/alerts", True)["inhibit_rules"][0]
        self.assertEqual(rule["equal"], ["environment", "cluster", "vhost", "queue"])
        self.assertIn('severity="critical"', rule["source_matchers"])
        self.assertIn(
            'alertname=~"ProfilingRabbitReadyBacklog|ProfilingResultReadyBacklog"',
            rule["target_matchers"],
        )
        self.assertNotIn("ProfilingDeadLetterBacklog", " ".join(rule["target_matchers"]))


if __name__ == "__main__":
    unittest.main()
