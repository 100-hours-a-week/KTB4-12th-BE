# 선잘알 (Seonjalal) — Backend

받는 사람의 취향과 상황을 고려해 선물을 추천하고, 선물하기 과정을 돕는 서비스 **선잘알**의 백엔드 저장소입니다.

서비스: https://www.seonjalal.com/

## 주요 기능

- **회원·인증**: 회원가입, 로그인, JWT 기반 인증 및 토큰 재발급
- **선물 탐색**: 상품·카테고리 조회와 상품 상세 정보 제공
- **선물 추천**: 받는 사람의 선호와 비선호 정보를 반영한 선물 추천
- **선물 관리**: 선물 생성 및 관련 상태 처리
- **알림**: 선물 관련 이벤트 알림과 SSE 기반 실시간 전달
- **AI 기능 연동**: 추천 대화 및 프로파일링 서비스와의 비동기 연동
- **운영 지원**: 버그 제보 전달, 결제 상태 복구, 메시지 재처리 등 운영 도구

## 아키텍처

저장소는 역할에 따라 두 개의 Spring Boot 애플리케이션으로 구성됩니다.

| 애플리케이션 | 기본 포트 | 역할 |
| --- | ---: | --- |
| Main Backend | 8080 | 회원, 상품, 선물, 추천, 알림 등 주요 API |
| Payment Server | 8090 | 결제 요청 및 결제 상태 처리 |

Main Backend는 MySQL을 영속성 저장소로 사용하고, Redis를 인증·상품 관련 캐시 및 실시간 이벤트 전달에 활용합니다. 비동기 작업은 Outbox와 RabbitMQ를 이용해 요청 처리와 후속 작업을 분리합니다.

```text
Client
  |
  v
Main Backend --------------------> Payment Server
  |                                      |
  +--> MySQL <---------------------------+
  |
  +--> Redis
  |     +--> SSE event relay
  |
  +--> Outbox --> RabbitMQ --> Consumers
  |
  +--> AI services / AWS S3
```

> 상품 검색의 Elasticsearch 전환 및 Outbox 동기화 기능은 기본 비활성화 상태입니다. 별도 검증 환경에서 설정을 켜서 확인하며, 기본 실행은 MySQL 검색 경로를 사용합니다.

## 기술 스택

| 구분 | 기술 |
| --- | --- |
| Language | Java 25 |
| Framework | Spring Boot 4.1.1 |
| Build | Gradle |
| Database | MySQL, Flyway |
| Cache / Event | Redis |
| Messaging | RabbitMQ |
| Search | Elasticsearch (선택 기능) |
| Realtime | Server-Sent Events (SSE) |
| Storage | AWS S3 |
| Monitoring | Prometheus, Grafana, Sentry |
| Test | JUnit 5, Testcontainers |

## 시작하기

### 요구 사항

- JDK 25
- MySQL
- 프로젝트 설정에 따라 Redis 등 외부 인프라

### 환경 변수 설정

1. 저장소 루트의 예시 파일을 복사합니다.

   ```bash
   cp .env.example .env
   ```

2. `.env`에 로컬 MySQL 접속 정보와 실행에 필요한 값을 입력합니다.
3. 실제 비밀번호, 토큰, 키 등 민감한 값은 Git에 커밋하지 않습니다.

환경 변수의 전체 목록과 기능별 기본값은 [`.env.example`](.env.example)을 참고하세요.

### 빌드

저장소 루트에서 전체 모듈을 빌드합니다.

```bash
./gradlew build
```

### 애플리케이션 실행

각 애플리케이션은 필요한 인프라가 실행 중인 상태에서 시작합니다.

```bash
# Main Backend (http://localhost:8080)
./gradlew :main-backend:bootRun

# Payment Server (http://localhost:8090)
./gradlew :payment-server:bootRun
```

### 테스트

```bash
# 전체 테스트
./gradlew test

# 애플리케이션별 테스트
./gradlew :main-backend:test
./gradlew :payment-server:test
```

MySQL 통합 테스트는 Testcontainers를 사용합니다. Elasticsearch 연동 테스트는 기본 테스트에서 제외되며, 로컬 Elasticsearch 검증 환경을 별도로 구성한 경우에만 실행합니다.

## API 테스트

Postman 컬렉션과 로컬 환경 파일은 `docs/postman`에 있습니다.

- `gift-api.postman_collection.json`: API 요청 모음
- `gift-local.postman_environment.json`: 로컬 요청 환경 변수

1. MySQL을 실행하고 Main Backend를 구동합니다.
2. 두 파일을 Postman으로 Import한 뒤 `Gift Local` 환경을 선택합니다.
3. 회원가입 전에 약관 조회 API를 먼저 실행합니다.
4. 인증이 필요한 API는 회원가입 후 로그인하여 발급받은 Access Token으로 요청합니다.

토큰 재발급과 로그아웃 요청에는 로그인 과정에서 발급된 Refresh Token Cookie와 허용된 `Origin` 헤더가 필요합니다.

## Docker

두 애플리케이션의 Docker 빌드는 저장소 루트를 Build Context로 사용합니다.

```bash
docker build -f main-backend/Dockerfile -t seonjalal-main-backend:local .
docker build -f payment-server/Dockerfile -t seonjalal-payment-server:local .
```

두 애플리케이션의 Health Check 경로는 `/actuator/health`입니다. Payment Server는 외부에 직접 공개하지 않고 Main Backend가 접근할 수 있는 내부 네트워크에서 실행합니다.

## 개발 환경 설정

### Git Hooks

저장소에서 공유하는 Git Hook을 활성화합니다.

```bash
git config core.hooksPath .githooks
```

설정 여부는 다음 명령으로 확인할 수 있습니다.

```bash
git config --get core.hooksPath
```

현재 저장소의 로컬 Git 설정에만 적용되므로 clone 후 각 개발자가 한 번씩 실행해야 합니다. pre-commit Hook은 `.env` 또는 현재 셸의 환경 변수를 사용해 `./gradlew build`를 실행합니다. 테스트가 MySQL에 연결하므로 해당 DB가 실행 중이어야 합니다.

### 코드 포맷

프로젝트의 `.editorconfig`와 IntelliJ Project Code Style을 사용합니다. IntelliJ의 `Settings > Tools > Actions on Save`는 다음과 같이 설정합니다.

- Reformat code: On
- Optimize imports: On
- Rearrange code: Off
- Code cleanup: Off
