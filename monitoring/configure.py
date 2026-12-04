"""Render Prometheus/MySQL configuration from exported environment variables (stdlib only)."""
import json
import os
import re
from pathlib import Path
from urllib.parse import urlsplit


def alertmanager_config(webhook, discord_enabled=False):
    if any(char in webhook for char in "\r\n\0"):
        raise ValueError("Local webhook must contain no line breaks")

    url = urlsplit(webhook)
    if (
        url.scheme != "http"
        or url.hostname not in {
            "localhost",
            "127.0.0.1",
            "host.docker.internal",
            "host.testcontainers.internal",
        }
        or url.username
        or url.password
        or url.query
        or url.fragment
    ):
        raise ValueError(
            "Local verification requires an HTTP webhook "
            "on a local host without credentials"
        )

    route = {
        "receiver": "local-verification",
        "group_by": ["alertname"],
        "group_wait": "10s",
        "group_interval": "10s",
        "repeat_interval": "4h",
    }

    receivers = [
        {
            "name": "local-verification",
            "webhook_configs": [
                {
                    "url": webhook,
                    "send_resolved": True,
                }
            ],
        }
    ]

    inhibit_rules = [
        {
            "source_matchers": [
                'component="profiling"',
                'severity="critical"',
                'alertname=~"ProfilingRequestQueueFull|ProfilingResultQueueFull"',
            ],
            "target_matchers": [
                'component="profiling"',
                'alertname=~"ProfilingRabbitReadyBacklog|ProfilingResultReadyBacklog"',
            ],
            "equal": [
                "environment",
                "cluster",
                "vhost",
                "queue",
            ],
        }
    ]

    if discord_enabled:
        profiling_alerts = (
            "ProfilingRequestQueueFull"
            "|ProfilingResultQueueFull"
            "|ProfilingRabbitReadyBacklog"
            "|ProfilingResultReadyBacklog"
            "|ProfilingQueueWithoutConsumers"
            "|ProfilingDeadLetterBacklog"
            "|ProfilingPublishPaused"
            "|ProfilingPublishBlocked"
            "|ProfilingResultConsumerManualRecoveryRequired"
            "|ProfilingPublishDbRecordFailure"
            "|ProfilingPublishBacklog"
        )

        route["routes"] = [
            {
                "receiver": "be-error-discord",
                "matchers": [
                    'component="payment-rabbitmq"',
                    'alertname=~"PaymentRabbitDLQ.*|PaymentRabbitDeliveryLimitExceeded|PaymentRabbitQueueDepth.*"',
                ],
                "group_by": ["alertname", "queue"],
            },
            {
                "receiver": "profiling-discord",
                "matchers": [
                    'component="profiling"',
                    f'alertname=~"{profiling_alerts}"',
                ],
                "group_by": [
                    "alertname",
                    "environment",
                    "cluster",
                    "vhost",
                    "queue",
                ],
                "group_wait": "10s",
                "group_interval": "1m",
                "repeat_interval": "4h",
            },
        ]

        receivers.append(
            {
                "name": "be-error-discord",
                "discord_configs": [
                    {
                        "webhook_url_file": "/etc/alertmanager/discord-webhook",
                        "send_resolved": True,
                    }
                ],
            }
        )

        receivers.append(
            {
                "name": "profiling-discord",
                "discord_configs": [
                    {
                        "webhook_url_file": "/etc/alertmanager/discord-webhook",
                        "send_resolved": True,
                        "title": (
                            '[프로파일링 MQ · '
                            '{{ if eq .Status "firing" }}발생{{ else }}해소{{ end }}] '
                            "{{ .CommonLabels.alertname }}"
                        ),
                        "message": (
                            "환경: {{ .CommonLabels.environment }}\n"
                            "클러스터: {{ .CommonLabels.cluster }}\n"
                            "가상 호스트: {{ .CommonLabels.vhost }}\n"
                            "큐: {{ .CommonLabels.queue }}\n"
                            "{{ range $index, $alert := .Alerts }}"
                            "{{ if lt $index 3 }}\n"
                            "- {{ $alert.Annotations.summary }}\n"
                            "{{ with $alert.Labels.instance }}인스턴스: {{ . }}\n{{ end }}"
                            "{{ with $alert.Labels.reason }}원인: {{ . }}\n{{ end }}"
                            "{{ with $alert.Annotations.current_ready }}Ready: {{ . }}건\n{{ end }}"
                            "{{ with $alert.Annotations.description }}{{ . }}\n{{ end }}"
                            "{{ end }}"
                            "{{ end }}"
                            "{{ if gt (len .Alerts) 3 }}"
                            "\n추가 경보는 모니터링 화면에서 확인하세요.\n"
                            "{{ end }}"
                            "\n조치 기준: "
                            "https://app.notion.com/p/42b1885e7728802d9555d6cf433bc904\n"
                            "{{ if eq .Status \"resolved\" }}"
                            "\n해당 경보 조건이 해제되었습니다. 전체 작업 완료를 뜻하지 않습니다."
                            "{{ end }}"
                        ),
                    }
                ],
            }
        )

    return {
        "route": route,
        "receivers": receivers,
        "inhibit_rules": inhibit_rules,
    }

def validate_discord_webhook(webhook):
    if any(char in webhook for char in "\r\n\0"):
        raise ValueError("Alertmanager Discord webhook must contain no line breaks")
    url = urlsplit(webhook)
    if (url.scheme != "https" or url.hostname not in {"discord.com", "discordapp.com"}
            or not url.path.startswith("/api/webhooks/") or url.username or url.password
            or url.query or url.fragment):
        raise ValueError("Alertmanager requires an HTTPS Discord webhook URL")


def required(name):
    value = os.environ.get(name, "")
    if not value or any(char in value for char in "\r\n\0"):
        raise ValueError(f"{name} must be set and contain no line breaks")
    return value


def configure():
    password = required("MONITORING_PASSWORD")
    if len(password) < 32:
        raise ValueError("MONITORING_PASSWORD must contain at least 32 characters")
    interval = os.environ.get("PROMETHEUS_SCRAPE_INTERVAL", "15s")
    if not re.fullmatch(r"[1-9][0-9]*(ms|s|m)", interval):
        raise ValueError("Invalid PROMETHEUS_SCRAPE_INTERVAL")
    port = int(os.environ.get("MYSQL_EXPORTER_PORT", "3306"))
    if not 1 <= port <= 65535:
        raise ValueError("Invalid MYSQL_EXPORTER_PORT")
    target = os.environ.get("APP_METRICS_TARGET", "host.docker.internal:8081")
    host = os.environ.get("MYSQL_EXPORTER_HOST", "host.docker.internal")
    user = required("MYSQL_EXPORTER_USER")
    mysql_password = required("MYSQL_EXPORTER_PASSWORD")
    if any(char in target + host for char in "\r\n\0"):
        raise ValueError("Targets must contain no line breaks")

    runtime = Path(__file__).resolve().parent / "runtime.tmp"
    runtime.mkdir(mode=0o700, exist_ok=True)
    runtime.chmod(0o700)
    discord_webhook_file = runtime / "alertmanager-discord-webhook"
    if discord_webhook_file.exists():
        discord_webhook_file.chmod(0o644)
    # JSON is valid YAML, so no YAML dependency or shell interpolation is needed.
    jobs = [
        {"job_name": "spring", "metrics_path": "/actuator/prometheus",
         "basic_auth": {"username": "prometheus", "password_file": "/etc/prometheus/monitoring-password"},
         "static_configs": [{"targets": [target]}]},
        {"job_name": "mysql", "static_configs": [{"targets": ["mysqld-exporter:9104"]}]},
        {"job_name": "cadvisor", "static_configs": [{"targets": ["cadvisor:8080"]}],
         "metric_relabel_configs": [{"action": "labeldrop", "regex": "container_label_.*"}]},
        {"job_name": "prometheus", "static_configs": [{"targets": ["localhost:9090"]}]},
    ]
    amount, unit = re.fullmatch(r"([1-9][0-9]*)(ms|s|m)", interval).groups()
    timeout_ms = min(int(amount) * {"ms": 1, "s": 1000, "m": 60000}[unit], 5000)
    config = {"global": {"scrape_interval": interval, "scrape_timeout": f"{timeout_ms}ms"}, "scrape_configs": jobs}
    discord_webhook = ""
    if os.environ.get("PROFILING_MONITORING_ENABLED", "false") == "true":
        rabbit = required("RABBITMQ_METRICS_TARGET")
        if any(char in rabbit for char in "/@?# "):
            raise ValueError("RABBITMQ_METRICS_TARGET must be host:port without URL or credentials")
        jobs.extend([
            {"job_name": "rabbitmq", "static_configs": [{"targets": [rabbit]}]},
            {"job_name": "rabbitmq-queues", "metrics_path": "/metrics/detailed",
             "params": {"family": ["queue_coarse_metrics", "queue_consumer_count"],
                        "vhost": [os.environ.get("SPRING_RABBITMQ_VIRTUAL_HOST",
                                                 os.environ.get("RABBITMQ_VHOST", "gift"))],
                        "queue": ["^profiling[.](request|result)([.]failed)?$"]},
             "static_configs": [{"targets": [rabbit]}]},
            {"job_name": "rabbitmq-payment-queues", "metrics_path": "/metrics/detailed",
             "params": {"family": ["queue_coarse_metrics", "queue_consumer_count",
                                    "queue_delivery_metrics", "queue_metrics", "exchange_metrics"],
                        "vhost": ["gift"],
                        "queue": ["^gift[.](receipt[.]email|roulette|coupon[.]restore|payment[.](approval|cancellation)[.]recovery)[.](q|dlq)$"]},
             "static_configs": [{"targets": [rabbit]}]},
        ])
        config["global"]["evaluation_interval"] = "15s"
        config["rule_files"] = [
            "/etc/prometheus/profiling-alerts.yml",
            "/etc/prometheus/payment-rabbitmq-alerts.yml",
            "/etc/prometheus/product-view-alerts.yml",
        ]
        config["alerting"] = {"alertmanagers": [{"static_configs": [{"targets": ["alertmanager:9093"]}]}]}
        webhook = os.environ.get("LOCAL_ALERT_WEBHOOK_URL", "http://host.docker.internal:19093/alerts")
        discord_webhook = os.environ.get("ALERTMANAGER_DISCORD_WEBHOOK_URL", "")
        if discord_webhook:
            validate_discord_webhook(discord_webhook)
        (runtime / "alertmanager.yml").write_text(
            json.dumps(alertmanager_config(webhook, bool(discord_webhook)), indent=2) + "\n"
        )
    monitoring_environment = os.environ.get(
        "MONITORING_ENVIRONMENT",
        "local",
    )
    monitoring_cluster = os.environ.get(
        "MONITORING_CLUSTER",
        "gift-local",
    )

    for label_value in (monitoring_environment, monitoring_cluster):
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", label_value):
            raise ValueError("Invalid monitoring environment or cluster")

    for job in jobs:
        for target_group in job.get("static_configs", []):
            labels = target_group.setdefault("labels", {})
            labels.setdefault("environment", monitoring_environment)
            labels.setdefault("cluster", monitoring_cluster)
    discord_webhook_file.write_text(discord_webhook)
    (runtime / "prometheus.yml").write_text(json.dumps(config, indent=2) + "\n")
    (runtime / "monitoring-password").write_text(password)
    # MySQL option-file quoting: backslashes and double quotes must be escaped.
    def quote(value):
        return '"' + value.replace('\\', '\\\\').replace('"', '\\"') + '"'
    (runtime / "exporter.cnf").write_text(
        f"[client]\nhost={quote(host)}\nport={port}\nuser={quote(user)}\npassword={quote(mysql_password)}\n")
    # Individual read-only bind mounts must be readable by exporter container UIDs.
    for name in ("prometheus.yml", "monitoring-password", "exporter.cnf"):
        (runtime / name).chmod(0o644)
    discord_webhook_file.chmod(0o644)
    if "alerting" in config:
        (runtime / "alertmanager.yml").chmod(0o644)
    print("Generated monitoring/runtime.tmp configuration; secrets were not printed.")


if __name__ == "__main__":
    configure()
