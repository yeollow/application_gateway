# Application Gateway

Kotlin/JVM 기반의 HTTP/1.1 Reverse Proxy Gateway. 외부 HTTP 프레임워크(Netty, Spring 등)를 쓰지 않고 `java.net.ServerSocket`으로 직접 소켓을 받아 RFC 9112에 맞춰 HTTP를 파싱/직렬화하고, 라우팅·로드밸런싱·헬스체크·커넥션 풀링·메트릭 수집까지 직접 구현한다.

- 엔트리포인트: `gateway.GatewayApplicationKt` (`src/main/kotlin/GatewayApplication.kt`)
- 기본 포트: Gateway `9000`, Prometheus `9091`
- JDK 21, Kotlin 2.2.21, Gradle Kotlin DSL

---

## 1. 전체 아키텍처

```
Client ──► ServerSocket(9000)
            │
            ▼
       ThreadPoolExecutor (core=max=30, bounded queue, AbortPolicy)
            │
            ▼
       HttpParser (RFC 9112)
            │
            ▼
       FilterChain
         ├─ AccessLogFilter   (JSON access log, 전체 elapsed 측정)
         └─ RequestIdFilter   (UUID v4 X-Request-Id 발급)
            │
            ▼
       Router (longest-prefix match, Ant-style pattern)
            │
            ▼
       Route.chooseTarget()
         ├─ TargetHealthManager (healthy set 조회)
         └─ RoundRobinBalancer   (AtomicInteger 기반)
            │
            ▼
       ReverseProxy
            │
            ▼
       UpstreamConnectionPool (target별 Semaphore + LinkedBlockingDeque)
            │
            ▼
       Upstream
```

실행 흐름 (`GatewayServer.kt`):

1. `acceptLoop()` — `serverSocket.accept()` 루프, 수락된 소켓을 `ThreadPoolExecutor`에 제출.
2. 큐가 포화되어 `RejectedExecutionException`이 나면 `gateway_thread_pool_rejected_total` 증가시키고 `503 Service Unavailable` 응답.
3. `processRequest()` — 소켓 `soTimeout=3000ms` 설정 후 파싱 → FilterChain → routing → respond.
4. `respond()` — `gateway_request_duration_seconds`, `gateway_requests_total{status,method,route}` 기록, 응답에 `Connection: close` 강제, 소켓 종료.
5. 라우팅 실패 / 업스트림 도달 실패 시 `HttpResponse` 에러 팩토리로 일관된 JSON 응답 반환.
6. Shutdown hook: ServerSocket → ThreadPool(30s grace) → HealthChecker → ConnectionPool 순서로 정리.

---

## 2. HTTP Parser / Writer (`http/`)

RFC 9112를 기반으로 바이트 레벨에서 직접 파싱한다. `HttpParser.kt`가 핵심이며 헤더는 US-ASCII 텍스트, 바디는 원본 `ByteArray`로 취급해 gzip 등 바이너리 본문이 손실 없이 통과한다.

### 파싱 제한 및 검증

| 항목 | 값 / 동작 | 근거 |
| --- | --- | --- |
| MAX_REQUEST_LINE_LENGTH | 8320 bytes (Nginx `large_client_header_buffers` 관례) | RFC 9112 §3 |
| MAX_BODY_SIZE | 1 MB | 자체 정책 |
| PARSE_DEADLINE_MS | 60,000 ms (파싱 전체 데드라인) | Slow HTTP 방어 |
| ALLOWED_METHODS | GET/POST/PUT/DELETE/PATCH/HEAD/OPTIONS | `MAX_METHOD_LENGTH` 기준으로 501/405 구분 |
| Host 헤더 | 누락·중복 모두 400 | RFC 9112 §3.2 |
| obs-fold (줄 접기) | 거부(400) | Request Smuggling 방지 |
| Bare CR | 거부(400) | RFC 9112 |
| field-name 뒤 공백 | 거부(400) | `Content-Type : v` 형태 차단 |
| 응답 `Transfer-Encoding: chunked` | 디코딩하여 단일 body로 변환, `Content-Length`로 재작성 | RFC 9112 §6 |
| 응답 `Content-Length` + `Transfer-Encoding` 동시 | `Transfer-Encoding` 우선 | RFC 9112 smuggling 권고 |

### 에러 매핑

`HttpParseException`을 기반 클래스로 아래와 같이 분화되어 있고, `GatewayServer.handleRequestError()`가 각각 대응하는 `HttpResponse`로 변환한다.

- `UriTooLongException` → 414
- `ContentTooLargeException` → 413
- `MethodNotAllowedException` → 405
- `MethodNotImplementedException` → 501
- `HttpParseException` (그 외) → 400
- `SocketTimeoutException` → 408 Request Timeout (Slow HTTP 의심)
- `IdleConnectionException` → 응답/메트릭 없이 조용히 종료 (Chrome preconnect 등 유휴 연결 분리)

### 응답 팩토리

`HttpResponse.Companion`에 상태별 JSON 응답 빌더가 정의되어 있다: `badRequest`, `unauthorized`(+ `WWW-Authenticate`), `notFound`, `tooManyRequests`(+ `Retry-After`), `internalServerError`, `badGateway`, `gatewayTimeout`, `contentTooLarge`, `uriTooLong`, `methodNotAllowed`, `notImplemented`, `requestTimeout`, `serviceUnavailable`. 모두 `Content-Type: application/json`, `Connection: close`가 기본으로 붙는다.

---

## 3. Routing (`routing/`)

- `ConfigLoader`가 반환한 `RouteConfig` 목록을 `Router`가 받아 `pathPattern.length` 내림차순(longest prefix)으로 정렬.
- `Route`는 Ant-style 패턴을 정규식으로 변환한다.
  - `/**` → `(/.*)?`
  - `/*`  → `/[^/]+`
- `Route.rewritePath(path)` — 매칭된 static prefix를 제거하고 `prefixPath`를 앞에 붙여 업스트림용 경로로 재작성한다. 예: 패턴 `/game/**`, prefixPath `/api/v1`, 요청 `/game/topics/15` → 업스트림 `/api/v1/topics/15`.
- 요청에는 `X-Route-Id` 헤더가 주입되어 메트릭/로그 라벨로 사용된다.

현재 `ConfigLoader.load()`에 하드코딩된 기본 라우트:

| id | pattern | prefixPath | targets | health |
| --- | --- | --- | --- | --- |
| `game-api` | `/game/**` | `/api/v1` | `localhost:8080`, `:8081`, `:8082` | TCP |

---

## 4. Load Balancing (`loadbalance/`)

- `LoadBalancer` 인터페이스: `choose(targets)` 하나.
- 현재 구현체는 `RoundRobinBalancer` 단일. `AtomicInteger.getAndIncrement() & Int.MAX_VALUE`로 음수 wrap-around를 방지한 뒤 `% targets.size`.
- 선택 대상은 `TargetHealthManager`가 반환한 **healthy 타겟의 스냅샷**이다.

---

## 5. Health Check (`health/`)

- `HealthChecker` — 데몬 `ScheduledExecutorService`, 기본 `intervalMs=5000`.
- Route 단위로 `HealthCheckEntry(config, healthManager)`를 받아 각 target에 대해 Strategy 실행.
- `unhealthyThreshold=2` — 연속 실패 카운터가 임계값 이상이 되어야 unhealthy로 전환 (`TargetHealthManager.isOverFailureThreshold` → `markUnhealthy`).
- `TargetHealthManager`
  - `healthyTargets`: `Collections.synchronizedSet`, 스냅샷 반환 시 `synchronized(...) { toList() }`.
  - `failureCounts`: `ConcurrentHashMap` + `merge`로 원자 증분.
  - **요청 시점 failover**: `ReverseProxy`가 `UpstreamUnreachableException`을 던지면 `GatewayServer.handleRouting()`이 즉시 `markUnhealthy`를 호출하고 다음 target으로 재시도한다(`gateway_failover_total{route}` 증가).

### Strategy

- `TcpStrategy` — `Socket().connect(..., timeoutMs)`로 TCP 3-way만 확인. 기본 `timeoutMs=2000`. 현재 기본값.
- `HttpActuatorStrategy` — 스펙은 정의돼 있으나 **`TODO()` 상태**. `/actuator/health`의 `status: UP` 확인용으로 예약.

---

## 6. Connection Pool (`pool/`)

Upstream과의 TCP 연결을 target별로 풀링. keep-alive 재사용을 통해 연결 생성 비용을 줄이면서, 풀 고갈 시 기다리지 않고 빠르게 503을 돌려주는 것이 목표.

### 자료구조

- `pools: ConcurrentHashMap<TargetConfig, LinkedBlockingDeque<Connection>>` — target별 유휴 커넥션 스택(`offerFirst`/`pollFirst`로 LIFO 재사용).
- `semaphores: ConcurrentHashMap<TargetConfig, Semaphore>` — target별 permit = `maxPoolSize`로 동시성 상한 강제.
- `Connection` — `socket`, `createdAt`, `lastUsedAt`(`@Volatile`), `usageCount`(`AtomicInteger`).

### ConnectionPoolConfig 기본값

| 필드 | 기본값 | 의미 |
| --- | --- | --- |
| minPoolSize | 5 | evictor가 유지하는 최소 유휴 연결 |
| maxPoolSize | 10 | target별 동시 사용 상한 (Semaphore permit 수) |
| borrowTimeoutMs | 3000 | permit 획득 대기 한계 — 초과 시 `ConnectionPoolException` → 503 |
| idleTimeoutMs | 30000 | 유휴 커넥션 만료 |
| connectTimeoutMs | 3000 | TCP connect 타임아웃 |
| evictIntervalMs | 10000 | evictor 주기 |
| maxUsagePerConnection | 90 | 한 연결로 처리할 수 있는 최대 요청 수. 초과 시 풀 복귀 시점에 폐기 |

### `useConnection(target, retries, action)` 흐름

1. `acquirePermit` — `semaphore.tryAcquire(borrowTimeoutMs)`. 실패 시 `ConnectionPoolListener.onAcquireTimeout`을 호출하고 `ConnectionPoolException`.
2. `borrowFromPool` — 유휴 큐에서 pop, `isAlive && !idleExpired && !exhausted`를 모두 만족하는 연결만 반환. 그렇지 않으면 소켓 close 후 `onClosed`. 전부 소진되면 `createConnection`으로 새 소켓 연결 + `onCreated`.
3. `action(connection)` 성공 → `markUsed()` 후 `releaseToPool` (permit 반납 + deque 선두 복귀).
4. 실패 → `invalidate`(소켓 close + permit 반납) 후, `IOException`(단, `SocketTimeoutException` 제외)이면 `retries` 횟수만큼 재시도.
5. 풀 복귀 시 `!isAlive || isExhausted || offerFirst 실패`인 연결은 즉시 폐기.

### Evictor

10초 주기로 각 target pool을 순회하며 `deque.size - minPoolSize`만큼의 여유분 중 `isIdleExpired || !isAlive`인 것을 제거한다. 즉 **최소 유휴 연결은 항상 확보**.

### 한계 (코드상 명시)

- `Connection.isAlive()`는 `!socket.isClosed && socket.isConnected`만 본다 — TCP half-close는 감지하지 못한다. 상대가 조용히 FIN을 보낸 경우는 다음 쓰기 시도에서야 발견되며, 이때 `useConnection`의 재시도 경로로 복구된다.

---

## 7. Reverse Proxy (`proxy/ReverseProxy.kt`)

- `forward(request, target, routeId)`:
  1. `setUpstreamHeaders` — `Host: target.host:port`, `Connection: keep-alive`, `Forwarded: for=<clientIp>;proto=http;by=quizgo-gateway` 주입.
  2. `connectionPool.useConnection(target) { ... }` 안에서
     - `socket.soTimeout = readTimeoutMs`(5000ms),
     - `HttpWriter.writeRequest` → `HttpParser.parseResponse`,
     - `gateway_upstream_duration_seconds{route,target}` 관측,
     - `[requestId] METHOD path → host:port status` 로깅,
     - 응답의 `Connection: close`를 존중해 연결을 폐기.
- 에러 매핑:
  - `ConnectionPoolException` → 503
  - `SocketTimeoutException` → 504 Gateway Timeout
  - `EOFException` → 503
  - 그 외 → `UpstreamUnreachableException` (상위 `GatewayServer`가 failover 트리거)

---

## 8. Filter Chain (`filter/`)

간단한 FIFO 체인. `FilterChain.proceed`가 재귀적으로 다음 필터를 호출하고, 필터가 모두 소진되면 routing lambda가 실행된다.

현재 등록된 필터 (순서대로, `FilterChainFactory`):

1. **AccessLogFilter** (최외곽)
   - 전체 처리 시간을 감싸 측정.
   - JSON 구조 로그: `timestamp, requestId, clientIp, method, path, statusCode, elapsedMs`.
   - 상태코드 기준 레벨 분기: 5xx=error, 4xx=warn, 그 외 info.
   - 로그 문자열은 RFC 8259에 맞춰 제어문자·따옴표·백슬래시를 `escapeJson`으로 이스케이프.
2. **RequestIdFilter**
   - **클라이언트가 보낸 `X-Request-Id`는 무시하고 항상 새로 발급** (로그 오염/추적 교란 방지).
   - UUID v4 전체(128bit)를 사용해 고동시성에서 충돌 회피.
   - 요청·응답 헤더에 모두 주입.

`Filter` 인터페이스는 `doFilter(request, chain): HttpResponse`로 단순해서 인증/Rate Limit 등 추가 필터를 쉽게 끼워 넣을 수 있다.


---

## 9. Metrics (`metrics/GatewayMetrics.kt`)

Prometheus Java Client 1.3.6. `HTTPServer.builder().port(metricsPort)`로 기본 9091에서 노출한다. `JvmMetrics`도 함께 등록.

| 이름 | 타입 | 라벨 | 설명 |
| --- | --- | --- | --- |
| `gateway_thread_pool_active` | Gauge | — | 활성 스레드 수 |
| `gateway_thread_pool_idle` | Gauge | — | 유휴 스레드 수 (`poolSize - activeCount`) |
| `gateway_thread_pool_queue_size` | Gauge | — | ThreadPool 큐 대기 수 |
| `gateway_thread_pool_rejected_total` | Counter | — | AbortPolicy로 거부된 요청 수 |
| `gateway_connection_pool_active` | Gauge | target | `maxPoolSize - availablePermits` |
| `gateway_connection_pool_idle` | Gauge | target | deque 크기 |
| `gateway_connection_pool_semaphore_available` | Gauge | target | 남은 permit 수 |
| `gateway_connection_pool_opened_total` | Counter | target | 새로 연 소켓 수 |
| `gateway_connection_pool_closed_total` | Counter | target | 닫힌 소켓 수 |
| `gateway_connection_pool_acquire_timeout_total` | Counter | target | permit 획득 타임아웃 수 |
| `gateway_requests_total` | Counter | status, method, route | 총 요청 수 |
| `gateway_request_duration_seconds` | Histogram | — | E2E 처리 시간(초) |
| `gateway_upstream_duration_seconds` | Histogram | route, target | 업스트림 응답 시간 |
| `gateway_failover_total` | Counter | route | failover 발생 수 |
| `gateway_upstream_healthy` | Gauge | route, target | 1=healthy / 0=unhealthy |

---

## 10. 설정 (`config/`)

현재 설정은 **코드 기반**(`ConfigLoader`)으로 아래 내용을 포함한다.

- `GatewayProperties(port, metricsPort, threadPoolSize, healthCheck, connectionPool, routes)`
- `HealthCheckConfig(intervalMs, unhealthyThreshold)`
- `ConnectionPoolConfig(...)`
- `RouteConfig(id, pathPattern, prefixPath, targets, healthCheck)`
- `TargetConfig(host, port)` + `parse("host:port")`
- `HealthCheckStrategyConfig` sealed class: `Tcp`, `HttpActuator` — `toStrategy()`로 구현체 매핑

### 기본 수치 요약

| 항목 | 값 |
| --- | --- |
| Gateway listen port | 9000 |
| Metrics port | 9091 |
| ThreadPool core/max | 30 (bounded queue 30, AbortPolicy) |
| Client soTimeout | 3000 ms |
| Upstream read timeout | 5000 ms |
| HealthCheck interval / threshold | 5000 ms / 2회 연속 실패 |
| Connection pool min/max | 5 / 10 |
| Connection pool borrow / idle / connect | 3000 / 30000 / 3000 ms |
| Evict interval | 10000 ms |
| maxUsagePerConnection | 90 |

---

## 12. 실행

```bash
./gradlew run
```

- Gateway: `http://localhost:9000`
- Metrics: `http://localhost:9091/metrics`

보조 스크립트: `run-gateway.sh`, `test-script.sh`. 로드 테스트 시나리오 및 튜닝 플레이북은 `docs/` 이하 참고(예: `5.wrk-load-test-scenarios.md`, `9.tuning-evidence-playbook.md`, `12.performance-measurement-guide.md`).

---

## 13. 아직 없는 것 / TODO

- **외부 설정 파일 로더** — YAML/JSON 기반 config는 없음. 라우트/타겟 변경 시 `ConfigLoader` 수정 필요.
- **Rate Limiter 체인 등록** — 구현은 존재하나 `FilterChainFactory`에 포함되지 않음. `RateLimit` / `RateLimit-Policy` 응답 헤더 주입부도 아직 없음.
- **HttpActuatorStrategy 본체** — `TODO()` 상태. 현재는 TCP 체크만 동작.
- **HTTPS / HTTP/2** — 평문 HTTP/1.1만 지원.
- **동적 target 가중치 / 알고리즘 다양화** — RoundRobin 외 전략 없음.
- **TCP half-close 감지** — 현재는 재시도 경로로 사후 복구만 가능.
- **인증·인가 필터** — `401` 응답 팩토리만 준비됨.
