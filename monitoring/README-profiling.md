# 프로파일링 요청·결과 큐 모니터링 전달 안내

## 클라우드 전달 파일

| 파일 | 적용 위치 |
| --- | --- |
| `grafana/dashboards/gift-profiling.json` | 기존 Grafana 대시보드 import 또는 file provisioning |
| `grafana/provisioning/dashboards/dashboards.yaml` | file provisioning 사용 시 기존 provider 재사용 |
| `profiling-scrape.example.yml` | 기존 Prometheus 설정에 scrape_configs/rule_files 병합 |
| `profiling-alerts.yml` | Prometheus rule_files 경로에 마운트 |
| `profiling-alerts.test.yml` | promtool 경보 조건 시험 |

예시의 주소·environment·cluster·vhost를 실제 값으로 교체한다. 기존 Prometheus 설정 전체를 덮어쓰지 않는다.
Prometheus Operator 환경에서는 같은 내용을 ServiceMonitor/PodMonitor와 PrometheusRule로 반영한다.
Grafana JSON은 기존 datasource UID `gift-prometheus`를 사용한다. 기존 운영 데이터 소스 UID로 모든 panel/variable의 datasource UID를 맞추거나 같은 UID의 데이터 소스를 연결한다.
로컬 Compose는 기존 provider와 볼륨 마운트가 JSON 폴더 전체를 읽으므로 provider YAML 추가 없이 자동 등록한다.

## 수집·화면

- `rabbitmq_prometheus` plugin의 기본 `/metrics`와 상세 `/metrics/detailed`를 **각 노드별로** 수집한다. AMQP 5672/5671·관리 UI 15672와 다른 metrics 포트이며 예시는 15692이다.
- 요청 `profiling.request`, 결과 `profiling.result`, DLQ `profiling.request.failed`·`profiling.result.failed` 네 큐를 수집한다.
- 상세 family는 `queue_coarse_metrics`·`queue_consumer_count`만 요청한다. 큐 정규식 지원은 운영 RabbitMQ 버전에서 확인한다.
- 접근 경로는 내부망으로 제한하며, TLS/인증/프록시는 실제 운영 기준에 맞춰 클라우드에서 적용한다. 비밀값은 전달 파일에 넣지 않는다.
- JSON은 environment/cluster/vhost 조회 변수를 제공한다. 로컬처럼 라벨이 없으면 All을 사용한다. 운영에서는 environment/cluster 라벨을 지정한다.
- 요청·결과 각각 ready/unacked/consumer 수, DLQ ready, 노드별 수집 상태를 표시한다. 요청 Consumer는 AI, 결과 Consumer는 BE이다.
- 동일 논리 큐의 노드별 표본을 합산하지 않고 environment/cluster/vhost/queue별 max로 조회한다. 이 화면은 복제본 수·쿼럼 가용성 검증을 대신하지 않는다.
- No data는 0으로 채우지 않는다. 각 노드의 up과 함께 보며, up=1도 모든 큐의 존재·표본 최신성·업무 정상 처리를 보장하지 않는다.

## 경보

요청·결과 큐 적체를 environment/cluster/vhost/queue별로 분리하며 기존 550건 기준은 제거했다.
- 요청 Ready >= 160이 1분 지속: 상한 200건의 80%에 해당하는 초기 조사 기준이다.
- 결과 Ready > 0이 1분 지속: 정상 실험의 Ready 최고 표본 0을 기준으로 장기 대기를 조사한다.
- 요청·결과 Ready > 0이면서 Consumer=0이 1분 지속: 소비자 부재를 조사한다.
- 발행 보류가 1분 지속: paused 지표로 판단하고 reason 지표로 원인을 확인한다. 원인이 바뀌어도 경보 대기시간을 초기화하지 않는다.
- DLQ Ready > 0이 1분 지속: 기존 조사·복구 경보를 유지한다.
이 기준은 초기 운영 조사 기준이며 자동 발행 제어·최대 처리량·완료시간 보장을 뜻하지 않는다.
Consumer 부재 규칙은 기능 OFF·수동 중지를 자동 구분하지 않는다. 대기 메시지를 보존하는 계획 중지에서는 해당 environment/cluster/vhost/queue로 silence한다. 빈 큐와 DLQ에는 Consumer 부재 경보를 적용하지 않는다.
경보는 조사용이며 자동 재개·요청 재발행·FAILED 전환·DLQ 재처리를 하지 않는다.
기존 발행 규칙에는 환경을 합치는 집계가 남아 있으므로, 여러 환경이 공유하는 Prometheus에 적용할 때 클라우드 담당자는 해당 규칙도 환경별로 분리한다.
Alertmanager 수신처·grouping(environment/cluster/vhost/queue/alertname)·반복 주기는 운영 설정에서 연결한다. 로컬 configure.py의 수신기는 검증용이며 운영 수신처가 아니다.

## 적용 확인

1. 노드별 targets UP와 네 큐의 실제 노출 확인. 지표가 없으면 0건으로 판단하지 않는다.
2. Grafana의 `Gift / Profiling Queues`에서 environment/cluster/vhost를 선택하고 요청·결과·DLQ 확인.
3. `promtool check config` 및 `promtool check rules`, 아래 규칙 시험 실행.
4. 격리 환경에서 메시지 대기·Consumer 부재·해제를 만들고 패널/경보/알림 해제를 확인한다. 운영 큐는 시험 목적으로 중지하지 않는다.

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s monitoring -p 'test_*.py'
docker run --rm --entrypoint promtool -v "$PWD/monitoring:/rules:ro" prom/prometheus:v3.15.0 test rules /rules/profiling-alerts.test.yml
```

공식 수집 계약: https://www.rabbitmq.com/docs/prometheus#detailed-endpoint

## 결과 소비 정상 처리 측정

- BE 결과 처리 시간 평균·95백분위수, 선택 구간 결과 처리 건수, 발행 후 결과 대기 작업, 집계 상태, DB 연결 풀 지표를 추가했다.
- `application-monitoring.yaml`의 `profiling.result.processing` 히스토그램은 monitoring 프로필로 BE를 재시작한 후부터 수집된다. 과거 95백분위수는 복원하지 않는다.
- 결과 처리 타이머는 리스너 처리 구간이며 오류·재시도 경로도 포함한다. 전체 AI 응답 시간이나 성공한 DB 저장만의 시간이 아니다.
- 결과 처리 구간 건수는 표본 기반 증가량이다. RECORDED와 ack는 중복되는 단계이므로 합산하지 않는다. 정확한 완료 건수·업무 성공 여부는 실험 식별자로 DB를 대조한다.
- 발행 후 결과 대기는 PUBLISHED·WAITING 작업이며 AI 분석 중 작업도 포함한다. 60초 집계이므로 마지막 완료 후 2분 더 수집한다.
- 최장 대기 지표는 기존 테스트 데이터의 시간대 불일치를 해소하기 전까지 이번 판정에서 제외한다.
- 연결 풀은 BE 전체 지표이며 프로파일링 전용 사용량이 아니다. 결과 큐에 요청 큐의 200건 기준선을 적용하지 않는다.
- 실시간 관찰은 5초 갱신·최근 30분, 대상 가상 호스트와 BE 인스턴스를 선택한다. 종료 후 절대 시간 구간으로 보존한다. 화면 갱신 간격은 원본 수집 간격을 바꾸지 않는다.
