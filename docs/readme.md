# 전환 분석 및 개선점

## HTTP Parsing RFC 준수 보완
- HTTP 파싱을 **[RFC 9112, Message Parsing](https://datatracker.ietf.org/doc/html/rfc9112#name-message-parsing)** 기준으로 검토하고, 미준수 항목을 보완한다.
    - 개행 처리 강화
        - CRLF(`\r\n`)를 표준 개행으로 인식, LF 단독(`\n`) 허용
        - Bare CR(`\r` + non-LF 또는 EOF)은 Request Smuggling 벡터로 즉시 거부 (400)
    - Request-Line 파싱
        - Request-Line 이전 빈 줄 1줄 허용 (HTTP/1.0 호환), 2줄 이상 거부 (400)
        - Request-Line 길이 제한 최대 8320바이트 (Nginx 8KB 기본값 + method/version 여유분), 초과 시 414 URI Too Long
        - Method 검증: 허용 목록(GET, POST, PUT, DELETE, PATCH, HEAD, OPTIONS) 최대 길이 초과 시 501, 목록에 없으면 405
    - 헤더 파싱 강화
        - **[RFC 9112, Obsolete Line Folding](https://datatracker.ietf.org/doc/html/rfc9112#name-obsolete-line-folding)**: obs-fold(SP/HTAB으로 시작하는 줄 접기)는 폐기된 문법이며 Request Smuggling 벡터로 거부 (400)
        - **[RFC 9112, Field Line Parsing](https://datatracker.ietf.org/doc/html/rfc9112#name-field-line-parsing)**: field-name과 콜론 사이 공백 금지 (400), 콜론 없는 헤더 거부 (400)
        - 개별 헤더 줄 길이 제한 최대 8192바이트 (Nginx 기본값), 초대형 헤더를 통한 메모리 고갈 공격 방어
        - **[RFC 9110, Host](https://www.rfc-editor.org/rfc/rfc9110#name-host-and-authority)**: Host 헤더 필수, 누락 또는 2개 이상 시 거부 (400)
    - Body 처리
        - Content-Length 기준 최대 1MB 제한, 초과 시 413 Content Too Large
        - Body는 바이트 단위로 읽어 멀티바이트 문자를 올바르게 처리
    - 응답 Transfer-Encoding 처리
        - Content-Length와 Transfer-Encoding 동시 존재 시 Transfer-Encoding 우선 처리
        - chunked 인코딩 파싱 지원
    - 개행 없는 요청 방어
        - CRLF 없이 한 줄로 전달된 요청(`GET / HTTP/1.1Host: localhost`)에 대해 다중 방어
        - parseRequestLine에서 공백 분리 시 3개가 아니면 400 Bad Request
        - 헤더가 파싱되지 않아 Host 누락으로 400 Bad Request
        - Request-Line 구간에서 maxLength=8320 초과 시 414 URI Too Long
### Slow HTTP 
soTimeout 설정으로, timeout 이전 시점까지 응답이 존재하지 않으면 408 Request Timeout을 반환한다. \
하지만, soTimeout은 개별 `read()` 요청에 대한 단위 Timeout으로 3초 마다 1 바이트 씩 전송하면 타임아웃이 갱신되어 thread를 장시간 점유 가능한 Slow HTTP 문제가 발생한다.
- soTimeout이 3초라고 가정. \
이를 HTTP `parse()` 전체에 단일 요청 제한 시간을 적용하여 검사하는 방식으로 개선이 필요하다. 


## API Gateway Filter 제거
Application Gateway는 L7 라우팅과 Load Balancing에 집중하며, 비즈니스 정책(인증, 인가, API 호출 제한)은 관심사 밖이다. \
이 기준에 따라 API 계층 관심사를 가진 필터를 제거하고, 해당 책임은 각 upstream 서비스 또는 별도 API Gateway에 위임한다. 

    - 판단 기준은, 비즈니스 도메인의 질문에 답하고 있다면 Application Gateway의 필터가 아니라고 판단한다.
- JwtAuthFilter: JWT 서명 검증과 Redis 블랙리스트 조회는 API 소비자의 신원 확인이라는 비즈니스 관심사다. \
- GatewaySecretFilter: 공유 시크릿 기반의 Gateway 경유 검증은 API Gateway가 유일한 진입점일 때 의미가 있다. Application Gateway에서는 이 신뢰를 네트워크 토폴로지(VPC, 보안 그룹)로 보장하므로, 애플리케이션 계층의 시크릿 주입은 불필요하다.
- HeaderSanitizeFilter: `X-User-Id`, `X-Gateway-Secret` 등 내부 헤더의 클라이언트 위조 차단은, 보호 대항 헤더 생산자가 제거 되었으므로 함께 제거한다.
- RateLimitFilter: API 호출 정책은 API Gateway의 역할이며, Application Gateway의 관심사인 Server 자원 보호는 ThreadPool 도입으로 대체한다.
- AccessLogFilter: 필터 자체는 유지하나, JWT 제거에 따라 userId 필드를 제거한다.


## LB, HealthCheck Probe 기능 구현
Application Gateway에서 upstream 서버의 가용성을 주기적으로 확인하여, 장애 target으로의 요청 전달을 방지한다. \
Health Check는 전략 패턴으로 추상화되어 있으며, Route별로 서로 다른 probing 방식을 적용할 수 있다.
- upstream tcp socket 연결 여부 확인을 위한 TcpStrategy probing이 기본 적용된다.
- HTTP health check url 호출 or Spring Actuator 등 별도의 probing strategy 방식 구현은 확장성만 염두한다.

```
┌──────────────┐         ┌──────────────────────┐         ┌───────────┐
│ HealthChecker│──쓰기──→│ TargetHealthManager   │←──읽기── │   Route   │
│ (스케줄링 +    │         │ (상태 소유자)           │         │ (타겟 선택) │
│  판정 위임)    │         │ healthyTargets       │         │           │
└──────┬───────┘         │ failureCounts        │         └─────┬─────┘
       │                 └──────────────────────┘               │
       │                                                        │
       ▼                                                        ▼
┌──────────────────┐                                  ┌─────────────────┐
│HealthCheckStrategy│                                 │  LoadBalancer   │
│ (프로빙 실행)       │                                  │ (round-robin)   │
├──────────────────┤                                  └─────────────────┘
│ TcpStrategy      │
│ HttpActuator     │
│ Strategy         │
└──────────────────┘
```

- **HealthChecker**: 단일 daemon 스레드로, 설정된 interval마다 모든 Route의 모든 target을 순차 probing하여 healthy 상태 판단을 `HealthTargetManager`에게 위임한다.  
- **TargetHealthManager**: target별 healthy/unhealthy 상태와 연속 실패 횟수를 관리하는 단일 소유자. 
  - `unhealthyThreshold`만큼 연속 실패해야 전환하여, 일시적 네트워크 지터로 인한 오탐을 방지한다.
  - 복구 시에는 1회 성공으로 즉시 healthy로 전환한다.
- **HealthCheckStrategy**: probing 방식의 추상화. TCP 소켓 연결 성공 여부만 확인하는 `TcpStrategy`를 기본으로 적용한다.
  - Spring Actuator HTTP endpoint 기반의 `HttpActuatorStrategy`로 확장 가능하다.
- **Route**: 요청 시 `TargetHealthManager`에서 healthy target의 스냅샷을 가져와 round-robin으로 선택한다. 
  - healthy target이 없으면 503 Service Unavailable을 반환한다.


### 문제점 및 개선 계획
- **요청 실패에 대한 health 상태 피드백 부재**: 현재, 주기적인 scheduled 검사만 upstream target의 healthy 상태를 변경하고 있기 때문에 아래와 같은 문제가 발생할 수 있다.
  - health check 주기 사이에 target이 장애가 되어도 장애 상황의 target으로 요청이 계속 전달된다.
  - 다음 health check 진행 전 까지 target 장애 상황을 판단하지 못하며, 지정된 `threshold` 실패 임계치 까지 scheudler 재시도를 기다려야 한다.
  - `threshold` * `interval` 사이 시간 만큼은 정상적인 응답이 불가능하다.
  - 따라서, target server로의 요청 실패 시 즉시 healthy 상태에 반영하는 로직을 추가하여 장애 감지 속도를 개선할 수 있다.
- **실패 요청의 healthy target 재시도 미지원**: upstream 요청 실패 시 같은 target에 1회 재시도하지만, 다른 healthy target으로 재시도하지 않는다.
  - LB 수준에서 다른 target으로 재전달하여 사용자 재요청 없이 처리할 수 있다.


## Thread Pool + GraceFul Shutdown 도입
기존 Application Gateway애서는, 하나의 Client의 요청이 Application Gateway의 thread 하나에 점유되어 upstream 요청을 반환하여 다음과 같은 문제가 발생

```
  Client ─── TCP ──→ ServerSocket.accept()
                          │
                          ▼
                     Thread { ... }.start()    ← OS 스레드 무한 생성
                          │
                          ├── parse()
                          ├── FilterChain
                          ├── proxy.forward()
                          ├── HttpWriter.write()
                          └── socket.close()
```
- 스레드 생성 상한 없음, 메모리 부족 문제 발생 가능성 다분
- timeout 지정 없음, task가 종료되지 않아 반환되지 않는 thread 존재 가능
- Application Gateway 즉시 종료, 처리 중 요청 유실

이를 Thread Pool 도입 및 GraceFul shutdown을 적용하여 개선.
```
 Client ─── TCP ──→ ServerSocket.accept()
                          │
                          ▼
                     soTimeout = 3000ms        ← Slow HTTP 방어
                          │
                          ▼
                ┌─── ThreadPoolExecutor ───┐
                │                          │
                │  ┌────────────────────┐  │
                │  │ Core Threads (200) │  │   ← core-size, max-size 지정
                │  │  T1  T2  ... T200  │  │
                │  └────────────────────┘  │
                │                          │
                │  ┌────────────────────┐  │
                │  │ Queue (200 slots)  │  │   ← blocking queue
                │  │  Q1  Q2  ... Q200  │  │
                │  └────────────────────┘  │
                │                          │
                │  풀+큐 모두 포화 시:         │
                │    RejectedExecution     │
                │  → 503 Service Unavailable│
                │  → socket.close()        │
                └──────────────────────────┘

                     SIGTERM / Ctrl+C 수신 시:
                ┌──────────────────────────────┐
                │ 1. 새 연결 수락 중단             │
                │ 2. 새 작업 거부                 │
                │ 3. 진행 중 작업 완료 대기 (30s)   │
                │ 4. 30s 초과 시 강제 종료         │
                │ 5. Health Check 종료          │
                │ 6. Connection Pool 종료       │
                └──────────────────────────────┘
```
- min개 이상, max 이하의 고정 thread pool 내에서 thread 재사용
    - thread pool 하한 / 상한 크기 조정 가능
- 진행 중 요청 완료 후 종료
- soTimeout 지정으로 종료 불가 task 제거

## Upstream Connection Pool
기존의 Gateway는 upstream server와의 매 연결마다 TCP socket을 생성하고 제거한다. \
socket close 시 4-way handshake를 통해 TIME_WAIT 상태로 임시 port를 점유하므로, 대량 요청 시 유휴 port가 고갈될 수 있다. \
또한 health check를 위한 TCP 연결도 불가능해져, 정상 upstream이 모두 unhealthy로 판단되는 문제가 발생할 수 있다.

이를 해결하기 위해 upstream 서버와의 TCP 연결을 풀링하여 소켓을 재사용하는 connection pool을 도입했다.

```
┌──────────────┐         ┌─────────────────────────┐         ┌──────────────┐
│ ReverseProxy │──사용──→│ UpstreamConnectionPool   │──관리──→│  Connection  │
│ (요청 전달)    │         │ (생명주기 관리)             │         │ (소켓 래퍼)    │
└──────────────┘         ├─────────────────────────┤         └──────────────┘
                         │ pools: 타겟별 유휴 Deque  │
                         │ semaphores: 타겟별 Permit │
                         │ scheduler: 유휴 정리      │
                         └─────────────────────────┘
```

- **ReverseProxy**: `useConnection`이라는 단일 고차함수만 호출하여, upstream target으로 reverse proxy 전 connection pool 내의 connection을 연결한다. 
  - 커넥션의 `borrow`, `release`, `invalidate` 재시도를 알 필요가 없다
 
- **UpstreamConnectionPool**: 커넥션의 전체 생명주기를 관리하는 핵심 컴포넌트.
    - target별 독립된 커넥션 풀(`LinkedBlockingDeque`)과 동시성 제어(`Semaphore`)를 운용
    - target당 동시 사용 커넥션 수를 `maxPoolSize`로 제한
    - daemon 스레드 스케줄러로 유휴 커넥션을 주기적으로 정리
      - `minPoolSize` 이상 유지
- **Connection**: TCP 소켓과 유휴 판단용 메타데이터(`lastUsedAt`)를 묶는 래퍼. `isAlive()`로 JVM 로컬 상태를 확인하고, `isIdleExpired()`로 유휴 시간 초과를 판단한다.

### 커넥션 동작 과정

```
요청 수신 → Route 선택 → healthy target 선택 (round-robin)
  │
  ▼
┌─────────────────────────────────────────────────────────────────┐
│ ① permit 획득                                                   │
│                                                                 │
│   Semaphore [■■■□□□□□ ... □]  (max=30, 사용중=3)                │
│              ↑                                                  │
│         tryAcquire(borrowTimeoutMs)                             │
│              ├─ 획득 성공 → 다음 단계                             │
│              └─ 타임아웃  → 503 Service Unavailable              │
└─────────────────────────────────────────────────────────────────┘
  │
  ▼
┌─────────────────────────────────────────────────────────────────┐
│ ② 커넥션 확보                                                    │
│                                                                 │
│   Quque (pollFirst →) [conn3, conn2, conn1]                     │
│                         │                                       │
│                    isAlive() && !isIdleExpired()?                │
│                    ├─ Yes → 재사용                                │
│                    └─ No  → close() 후 다음 탐색                  │
│                                                                 │
│   Quque 비어있음 → 새 TCP 소켓 생성 (connectTimeoutMs)            │
└─────────────────────────────────────────────────────────────────┘
  │
  ▼
┌─────────────────────────────────────────────────────────────────┐
│ ③ action 실행 (요청 전송 + 응답 수신)                              │
└─────────────────────────────────────────────────────────────────┘
  │
  ├─ 성공 ──────────────────────────┐
  │                                 ▼
  │              ┌──────────────────────────────────────────┐
  │              │ ④-a release                              │
  │              │                                          │
  │              │  markLastUsed()                          │
  │              │  (→ offerFirst) [conn, conn3, conn2, ...]│
  │              │                  ↑ 가장 앞에 반납          │
  │              │  permit 반환                              │
  │              └──────────────────────────────────────────┘
  │
  └─ 실패 ──────────────────────────┐
                                    ▼
                 ┌──────────────────────────────────────────┐
                 │ ④-b invalidate                           │
                 │                                          │
                 │  소켓 폐기 + permit 반환                   │
                 │                                          │
                 │  IOException (비 타임아웃)?                │
                 │  ├─ Yes, retries > 0 → ①부터 재시도       │
                 │  └─ No (SocketTimeoutException 등)        │
                 │    → 예외 전파 → 504 Gateway Timeout      │
                 └──────────────────────────────────────────┘
```

#### Semaphore와 permit
Semaphore는 target당 동시에 사용할 수 있는 커넥션 수를 제한하는 동시성 제어 도구다.\
permit은 "커넥션을 하나 사용할 수 있는 허가권"이며, `maxPoolSize`개가 발급된다.
- `borrow` 시 permit을 획득하고, `release`m`invalidate` 시 permit을 반환한다.
  - `withPermit`(`try-finally`)로 성공/실패/예외 모든 경로에서 permit 반환을 보장하여 permit 누수를 방지한다.
- 모든 permit이 소진되면 다른 스레드가 permit을 반환할 때까지 `borrowTimeoutMs`만큼 대기하며, 대기 시간 초과 시 503을 반환한다.
  - `tryAcquire` 과정에서 일어난다.

