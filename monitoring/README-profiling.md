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

요청·결과 큐를 environment/cluster/vhost/queue별로 구분하고 동일 큐의 노드별 표본은 max로 집계한다.

| 경보 | 조건 | 지속 시간 |
| --- | --- | --- |
| 요청 큐 접근 | Ready >= 160 | 1분 |
| 요청 큐 포화 | Ready >= 200 | 30초 |
| 결과 큐 대기 | Ready > 0 | 1분 |
| 결과 큐 포화 | Ready >= 50 | 30초 |
| 소비자 부재 | 요청·결과 Ready > 0, consumers = 0 | 1분 |
| DLQ 적체 | 요청·결과 실패 큐 Ready > 0 | 1분 |
| 신규 발행 보류 | profiling_publish_control_paused = 1 | 1분 |
| 결과 소비 수동 회복 필요 | 현재 PAUSED이며 CONFIGURATION·UNCLASSIFIED·AUTO_RESUME_LIMIT·STOP_FAILURE 사유 | 1분 |

결과 소비 중지 사유는 `profiling_result_consumer_paused{reason="..."}`로 노출한다. 재개·종료 후에는 이전 사유가 0이 된다. MANUAL·SHUTDOWN과 자동 회복 대상인 일시 장애는 수동 회복 필요 경보에서 제외한다.
발행 보류 경보는 paused 지표만으로 판정하며 사유가 바뀌어도 지속 시간은 초기화하지 않는다.
포화 경보는 순간 도달이 아닌 연속 관측 조건이며 실제 전달에는 수집·평가·묶음 대기 시간이 추가된다. 결과 대기 경보는 초기 조사 기준으로, 정상 유입에서도 자주 발생하면 대기시간·소비 진행 여부를 기준으로 보완한다.
Consumer 부재 규칙은 기능 OFF·수동 중지를 자동 구분하지 않는다. 대기 메시지를 보존하는 계획 중지에서는 해당 environment/cluster/vhost/queue로 silence한다. 빈 큐와 DLQ에는 Consumer 부재 경보를 적용하지 않는다.
경보는 조사용이며 자동 재개·요청 재발행·FAILED 전환·DLQ 재처리를 하지 않는다.
BLOCKED·장기 DB 대기·발행 결과 DB 기록 실패는 environment/cluster별로 집계한다. 다른 기존 집계 규칙은 다중 환경 활성화 전에 별도로 검토한다.
`configure.py`의 프로파일링 Discord 경로는 Webhook 설정 시 활성화된다. 같은 환경·클러스터·가상 호스트·큐의 포화 경보가 발생하면 관련 접근·대기 경보만 억제하며 DLQ는 억제하지 않는다. 실제 Discord 전달·억제·해소는 별도 연결 검증이 필요하다.
`ProfilingPublishPaused`의 생산 지표는 #640의 `ProfilingPublishControl`이 제공하며 현재 브랜치에도 해당 선행 변경을 통합했다. `AI_PROFILE_PUBLISH_CONTROL_ENABLED=true`로 활성화하고 실제 지표 수집을 확인한다. 기능 OFF·지표 없음은 발행 보류가 해소됐다는 뜻이 아니다. #654는 develop에 병합됐으며 해당 변경을 현재 브랜치에 반영했다. PR에서는 선행 장애 제어 변경을 제외한 알림·지표·검증 변경을 비교한다.

## 조사·복구 및 계획 점검

| 경보 | 조사·복구 순서 |
| --- | --- |
| 요청 접근·포화 | AI 소비자와 Ready/Unacked, 발행 보류 사유를 확인한다. AI 복구 후 큐 배출과 기존 정상 점검을 기다린다. 메시지를 삭제하거나 미발행 작업의 시도 횟수를 초기화하지 않는다. |
| 결과 대기·포화 | BE 결과 소비와 DB 쓰기 가능 여부를 먼저 확인한다. DB 복구 후 결과 소비를 먼저 정상화하고 앞단 발행의 기존 재개 조건을 확인한다. AI 결과 발행 실패는 AI 담당 범위와 함께 조사한다. |
| DLQ | 실패 큐와 원본 메시지 식별자를 제한된 운영 도구에서 조사한다. 코드·계약·데이터 원인을 해결한 뒤 기존 수동 복구 절차를 사용한다. 자동 삭제·전체 재전송을 하지 않는다. |
| 소비자 부재 | 기능 OFF·계획 중지·장애를 구분하고 해당 AI/BE 소비자를 확인한다. 대기가 남은 상태의 소비자 0을 정상으로 처리하지 않는다. |
| 수동 회복 필요 | reason 지표와 로그로 구성·미분류 오류·자동 재개 상한·중지 실패를 구분한다. 원인 해결 후 기존 인스턴스 확인이 있는 수동 재개 절차를 사용한다. |
| 발행 보류·BLOCKED·장기 대기·DB 기록 실패 | 현재 보류 사유, DB 상태 및 브로커 확인 결과를 확인한다. 실제 발행 실패 기록과 동일 요청 ID를 보존하고, 브로커 수락 여부가 불명확하면 무조건 재발행하지 않는다. |

계획 점검에서는 Alertmanager Silence에 `component="profiling"`, 대상 `alertname`, 실제 존재하는 environment/cluster/vhost/queue 또는 instance를 지정한다. 담당자·사유·종료 시각을 기록하고 종료 후 Silence 만료와 실제 소비·발행 회복을 확인한다. MANUAL은 수동 회복 필요 경보에서 제외되지만 소비자 부재 등의 경보는 별도 Silence가 필요하다.

메시지별 알림을 보내지 않으며 DLQ가 비워지지 않은 상태에서 신규 메시지가 추가될 때마다 별도 통지를 보장하지 않는다. 해소 알림은 해당 조건 해제이며 전체 작업 완료·메시지 손실 없음의 증거가 아니다.
프로파일링 수신처는 큐·발행·수동 회복에 필요한 경보를 명시적으로 선택한다. 일반 수집 실패·브로커 자원 경보는 기존 기본 수신 경로를 유지하며, 공통 인프라 채널과 중복 검토 후 별도로 연결한다.

## 적용 확인

1. 노드별 targets UP와 네 큐의 실제 노출 확인. 지표가 없으면 0건으로 판단하지 않는다.
2. Grafana의 `Gift / Profiling Queues`에서 environment/cluster/vhost를 선택하고 요청·결과·DLQ 확인.
3. `promtool check config` 및 `promtool check rules`, 아래 규칙 시험 실행.
4. 격리 환경에서 메시지 대기·Consumer 부재·해제를 만들고 패널/경보/알림 해제를 확인한다. 운영 큐는 시험 목적으로 중지하지 않는다.

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s monitoring -p 'test_*.py'
docker run --rm --entrypoint promtool -v "$PWD/monitoring:/rules:ro" prom/prometheus:v3.15.0 test rules /rules/profiling-alerts.test.yml /rules/profiling-notification-alerts.test.yml
./gradlew :main-backend:test --tests '*ProfilingResultListenerTest' --tests '*ProfilingResultListenerMetricsTest'
```

공식 수집 계약: https://www.rabbitmq.com/docs/prometheus#detailed-endpoint

## 로컬 연결 검증 결과 — 2026-12-04

현재 `feature/#655-profiling-mq-discord-alerts` 브랜치에 #640의 선행 변경을 통합하고 같은 브랜치에서 생성한 BE 실행 파일을 사용했다. 기존 사용자 DB와 `gift` 큐 대신 전용 DB·vhost에서 수행했으며 기존 서비스 메시지는 주입·삭제하지 않았다.

- 실제 요청 200건·결과 50건 적체 및 결과 DLQ 1건에서 Prometheus 경보 발생 확인.
- 같은 환경·큐의 접근·대기 경보 억제와 다른 환경·DLQ의 비억제 확인.
- 적체 제거·결과 소비 복구 후 양쪽 큐 배출, 정상 점검에 따른 발행 재개 및 경보 해제 확인.
- 빈 검증용 결과 큐 제거 시 실제 소비자가 `UNCLASSIFIED`로 중지되고 수동 회복 필요 경보 발생 확인. 원인 해결·수동 재개 후 큐 재선언, 소비 및 발행 회복과 경보 해제 확인.
- 실제 Discord 전송 집계는 검증 시작 4회에서 종료 22회로 증가했고 Discord 전송 실패는 0회였다. 운영자 화면에서 읽었는지를 뜻하는 수신 확인은 아니다.
- 별도 Alertmanager와 로컬 HTTP 수신기에서는 결제·프로파일링 경로, 환경별 억제, DLQ 비억제, 반복·해소 전달을 검증했다. 이 검사에만 반복 간격을 5초로 줄였고 실제 설정의 4시간 반복 주기를 기다리지는 않았다.
- 로컬 수신기 HTTP 503에서 전송 실패가 기록돼도 BE 수집은 UP였다. 실제 Discord 서비스 중단을 유발한 검사는 아니다.
- 관련 Java 74개, Python 7개 및 프로파일링·결제·상품 조회 경보 테스트 파일 4개 통과. CI의 Alertmanager 설정 생성·검사와 수신처 4종 검증 명령도 로컬에서 통과했다. 전체 프로젝트 테스트·원격 CI 완료를 의미하지 않는다.

시계열 224개·표본 26961개와 대시보드·이벤트·전송 집계·SHA-256 manifest는 저장소 외부 로컬 보관 디렉터리에 저장했다. 원본 시계열 JSON 보관이며 별도 저장소 백업·Grafana 재생 복원까지 검증한 것은 아니다.

검증 도구 실행 중 요청 소비자의 실행 라이브러리 누락, 격리 Alertmanager의 기동 대기, 비동기 큐 재선언 직후의 일시 404 폴링 문제가 있었다. 도구를 보완했으며 이전 기록도 보존하고 실제 회복 상태를 추가 확인했다.

## 결과 소비 정상 처리 측정

- BE 결과 처리 시간 평균·95백분위수, 선택 구간 결과 처리 건수, 발행 후 결과 대기 작업, 집계 상태, DB 연결 풀 지표를 추가했다.
- `application-monitoring.yaml`의 `profiling.result.processing` 히스토그램은 monitoring 프로필로 BE를 재시작한 후부터 수집된다. 과거 95백분위수는 복원하지 않는다.
- 결과 처리 타이머는 리스너 처리 구간이며 오류·재시도 경로도 포함한다. 전체 AI 응답 시간이나 성공한 DB 저장만의 시간이 아니다.
- 결과 처리 구간 건수는 표본 기반 증가량이다. RECORDED와 ack는 중복되는 단계이므로 합산하지 않는다. 정확한 완료 건수·업무 성공 여부는 실험 식별자로 DB를 대조한다.
- 발행 후 결과 대기는 PUBLISHED·WAITING 작업이며 AI 분석 중 작업도 포함한다. 60초 집계이므로 마지막 완료 후 2분 더 수집한다.
- 최장 대기 지표는 기존 테스트 데이터의 시간대 불일치를 해소하기 전까지 이번 판정에서 제외한다.
- 연결 풀은 BE 전체 지표이며 프로파일링 전용 사용량이 아니다. 결과 큐에 요청 큐의 200건 기준선을 적용하지 않는다.
- 실시간 관찰은 5초 갱신·최근 30분, 대상 가상 호스트와 BE 인스턴스를 선택한다. 종료 후 절대 시간 구간으로 보존한다. 화면 갱신 간격은 원본 수집 간격을 바꾸지 않는다.
