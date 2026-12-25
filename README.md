# approval-flow

A small Spring Boot + JDBC library for requests that a person must approve before code runs. It keeps a strict state table, supports multi-step approval, runs the business code at most once even when many people click at the same time, and writes an append-only audit log. An office-supply purchase REST app is included as an example.

AI 코딩 도구(Claude, Codex)와 함께 만들었습니다.

## 어떤 문제를 푸나

업무 시스템에는 "누가 승인하면 실행되는 일"이 많습니다. 휴가 신청, 비품 구매, 권한 부여 같은 것들입니다. 단순해 보여도 이런 상황에서 자주 틀어집니다.

- 팀장이 승인 단추를 두 번 눌렀거나 두 사람이 동시에 눌러서 구매가 두 번 실행됩니다.
- 승인받은 뒤 신청자가 수량을 2개에서 20개로 고쳤는데, 승인은 2개에 대한 것이었습니다.
- 신청한 사람이 자기 신청을 직접 승인합니다.
- 2차 승인자가 1차를 건너뛰고 먼저 승인합니다.
- 일주일 전 신청이 아무도 안 본 채로 남아 있다가 나중에 승인됩니다.
- "누가 언제 왜 승인했나"를 나중에 물으면 로그에서 더듬어야 합니다.

이 저장소는 위 여섯 가지를 한 곳에서 처리하는 작은 라이브러리입니다. 업무 코드는 `ApprovalHandler` 인터페이스 하나만 구현하면 됩니다.

## 상태 그림

```mermaid
stateDiagram-v2
    direction TB
    [*] --> PENDING: submit
    PENDING --> PENDING: 중간 단계 승인
    PENDING --> APPROVED: 마지막 단계 승인
    PENDING --> REJECTED: reject
    PENDING --> EXPIRED: 기한 지남
    PENDING --> INVALIDATED: 내용이 바뀜
    APPROVED --> EXECUTING: execute
    APPROVED --> INVALIDATED: 실행 직전에 내용이 바뀐 것을 발견
    EXECUTING --> EXECUTED: 업무 코드 성공
    EXECUTING --> FAILED: 업무 코드 예외
```

위 그림의 이동만 가능합니다. 이 표는 코드 한 곳(`Transitions`)에만 있고, 그 밖의 이동은 `NOT_ALLOWED`로 거절됩니다. `REJECTED`, `EXPIRED`, `INVALIDATED`, `EXECUTED`, `FAILED`는 끝 상태입니다.

## 쓰는 법

1. 표 만들기: `ApprovalSchema.create(dataSource)` 또는 `approval-flow-schema.sql`을 직접 실행합니다.
2. 종류마다 핸들러를 하나 구현합니다.

```java
@Component
class LeaveHandler implements ApprovalHandler {
    public String kind() { return "leave"; }

    // 1차는 TEAM_LEAD, 2차는 HR, 3일 안에 결정
    public ApprovalPolicy policy() {
        return ApprovalPolicy.of(Duration.ofDays(3), "TEAM_LEAD", "HR");
    }

    // 승인자가 본 내용을 문자열로. 라이브러리는 이 문자열의 SHA-256만 저장합니다.
    public String currentContent(String leaveId) { /* DB에서 읽어 문자열로 */ }

    // 승인이 끝난 뒤 실제로 할 일. 최대 한 번만 호출됩니다.
    public void execute(ApprovalRequest request) { /* 휴가 확정 */ }
}
```

3. 서비스를 만들고 호출합니다.

```java
ApprovalService approvals = new ApprovalService(jdbcTemplate, txManager, Clock.systemUTC(), handlers);

ApprovalRequest r = approvals.submit("leave", leaveId, "kim");
approvals.approve(r.id(), Actor.of("lee", "TEAM_LEAD"), 1);   // 1단계
approvals.approve(r.id(), Actor.of("park", "HR"), 2);         // 2단계
approvals.execute(r.id(), Actor.of("kim"));                   // 여기서 업무 코드가 한 번 돈다
approvals.history(r.id());                                    // 감사 기록
```

- 자기 신청 승인은 기본으로 막힙니다. 켜려면 `policy.allowingSelfApproval()`을 씁니다.
- 한 사람이 1차와 2차를 모두 승인하는 것도 기본으로 막힙니다. 역할이 둘 다 있어도 마찬가지입니다. 켜려면 `policy.allowingSameApprover()`를 씁니다.
- `approve`는 단계 번호를 받습니다. 지금 단계가 아니면 `STEP_ORDER`로 거절되어 낡은 화면이나 중복 클릭이 다른 단계를 승인하지 못합니다.
- `get(id)`는 기한이 지난 대기 요청을 `EXPIRED`로 보여 주기만 하고 쓰지 않습니다. 승인·거절을 시도하면 그때 저장되고, 정리 작업은 `expireOverdue()`를 스케줄러에서 따로 부릅니다.
- `execute`는 트랜잭션 밖에서 부릅니다. `@Transactional` 메서드 안에서 부르면 `IllegalStateException`으로 거절합니다. 바깥 트랜잭션이 되돌려지면 "실행 중" 선점도 함께 사라져 업무 코드가 두 번 돌 수 있기 때문입니다.
- 시계는 `Clock`을 넣어 줍니다(테스트에서 움직이는 시계를 씁니다).

### 예제 앱

```bash
mvn -B verify
java -jar approval-flow-example/target/approval-flow-example-0.1.0-SNAPSHOT.jar
```

사용자와 역할은 데모용 헤더 `X-User-Id`, `X-Roles`로 받습니다. 누구나 바꿀 수 있는 값이므로 실제로 쓰려면 앞에 인증을 두어야 합니다.

```bash
# 신청 (kim)
curl -s -X POST localhost:8080/orders -H 'X-User-Id: kim' -H 'Content-Type: application/json' \
     -d '{"item":"monitor","quantity":2,"unitPrice":150000}'
# 응답의 requestId 로 1차, 2차 승인 후 실행
curl -s -X POST 'localhost:8080/requests/<requestId>/approve?step=1' -H 'X-User-Id: lee' -H 'X-Roles: TEAM_LEAD'
curl -s -X POST 'localhost:8080/requests/<requestId>/approve?step=2' -H 'X-User-Id: park' -H 'X-Roles: FINANCE'
curl -s -X POST  localhost:8080/requests/<requestId>/execute -H 'X-User-Id: kim'
curl -s          localhost:8080/requests/<requestId>/history
```

| 응답 코드 | 뜻 |
|---|---|
| 200 / 201 | 성공 |
| 400 | 값 누락, 모르는 종류, 너무 긴 이름(60자 초과) |
| 403 | 역할이 다름, 자기 신청 승인, 같은 사람이 두 단계 승인 |
| 404 | 없는 요청 |
| 409 | 허용되지 않는 이동, 단계 순서 위반, 동시에 바뀜, 승인 뒤 내용이 바뀜 |
| 410 | 기한이 지남 |

## 로그

slf4j로 남기고, 라이브러리의 모든 줄에 요청 id(`request=`)가 있습니다(신청 자체가 거절되면 아직 id가 없어 `-`). 로그에서 id를 찾은 뒤 "누가"는 감사 기록(`history`)에서 봅니다.

| 수준 | 언제 | 볼 것 |
|---|---|---|
| ERROR | 업무 코드가 실패 (`business code failed`) | 예외 클래스, SQLState, 스택, 걸린 시간 |
| ERROR | 업무는 끝났는데 결과를 못 적음 (`outcome not confirmed`) | `outcome=`이 업무의 실제 결과. `EXECUTING`에 남았을 수 있으니 사람이 확인 |
| WARN | 부르는 쪽 트랜잭션이 되돌려져 상태 바뀜도 취소됨 | `from=`, `to=` |
| INFO | 상태가 바뀜, 거절됨, 내용이 바뀌었거나 사라짐 | `code=`와 `reason=`, `cause=HASH_DIFFERS`/`SUBJECT_GONE` |

사람 이름, 대상(`subjectRef`), 내용, 거절 사유, **예외 메시지**는 남기지 않습니다. 메시지에는 자료가 섞이기 쉬워서입니다. 그래서 어느 제약에 걸렸는지 같은 것은 SQLState와 스택의 줄 번호로 찾아야 합니다. 이 라이브러리가 다시 던진 예외를 앱이나 톰캣이 찍는 것까지 막지는 못합니다.

## 이렇게 정한 이유

**상태 기계 라이브러리(Spring Statemachine 등)를 쓰지 않았습니다.** 여기 상태는 여덟 개이고 이동은 여덟 가지뿐입니다. 표 하나(`Transitions`)와 그 표를 64칸 전수로 확인하는 테스트로 충분했고, 상태 정보를 DB 행 하나에 두어서 서버가 여러 대여도 같은 값을 봅니다. 라이브러리는 상태가 많거나 이벤트·가드·계층 상태가 필요해질 때 다시 고려할 수 있습니다.

**비관적 잠금(`SELECT ... FOR UPDATE`) 대신 판 번호를 조건으로 한 UPDATE를 썼습니다.** 모든 변경이 `UPDATE ... WHERE id = ? AND version = ? AND status = ?` 한 문장이고, 영향받은 행이 0이면 다른 사람이 먼저 바꾼 것이므로 `CONFLICT`를 돌려줍니다. 행 잠금은 이 UPDATE가 커밋될 때까지만 잡히고 업무 코드가 도는 동안에는 없어서, 업무 코드가 느려도 다른 요청을 막지 않습니다. 대신 지는 쪽은 기다리지 않고 바로 실패를 받으므로 호출하는 쪽이 다시 읽어 보는 처리를 해야 합니다.

**업무 코드를 트랜잭션 안에서 돌리지 않고 "실행 중(EXECUTING)" 상태로 먼저 선점했습니다.** 업무 코드가 메일이나 외부 API 같은 되돌릴 수 없는 일을 할 수 있기 때문입니다. 트랜잭션 안에서 돌리면 롤백이 되어도 부작용은 남습니다. 선점을 먼저 커밋하면 "최대 한 번"은 지켜지지만, 선점 직후 프로세스가 죽으면 요청이 `EXECUTING`에 남습니다(아래 "못 하는 것").

**내용 원문을 저장하지 않고 SHA-256만 둡니다.** 감사 기록에 개인정보나 업무 내용이 퍼지지 않게 하려는 선택입니다. 대신 "무엇이 바뀌었나"는 알 수 없고 "바뀌었다"는 것만 압니다.

## 못 하는 것

- **사람 확인은 하지 않습니다.** `Actor`는 호출하는 쪽이 넘겨 준 값을 믿습니다. 로그인과 권한 부여는 앞단의 일입니다.
- **프로세스가 업무 코드 실행 중에 죽으면 요청이 `EXECUTING`에 남습니다.** 자동으로 되살리거나 재시도하지 않습니다. 일부러 그렇게 했는데(재시도하면 두 번 실행될 수 있어서), 운영에서는 오래 남은 `EXECUTING`을 사람이 확인해야 합니다. 이를 찾는 도구는 없습니다.
- **누가 `execute`를 부를 수 있는지는 확인하지 않습니다.** 승인이 끝난 요청은 역할이나 신청자와 상관없이 누구의 이름으로도 실행됩니다. 필요하면 호출하는 쪽에서 막아야 합니다.
- **"최대 한 번"은 요청 하나에 대한 약속입니다.** 같은 대상(`subjectRef`)으로 신청을 두 번 만들어 둘 다 승인하면 업무 코드는 두 번 돕니다.
- **승인을 기다리는 중에 정책의 단계 수를 줄이면 안 됩니다.** 이미 그 단계를 넘어선 요청은 승인도 거절도 오류로 끝나고, 기한이 지나야 정리됩니다.
- **`FAILED` 요청의 재시도 길이 없습니다.** 새 요청을 만들어야 합니다.
- **내용 비교와 선점 사이에 틈이 있습니다.** 내용 지문을 확인한 뒤 `EXECUTING`으로 바꾸기 전 아주 짧은 시간에 내용이 바뀌면 놓칩니다. 업무 코드 안에서 한 번 더 확인하거나 내용 쪽에 잠금을 두어야 합니다.
- **감사 기록은 앱 코드에서 고칠 길이 없을 뿐, DB가 막아 주지는 않습니다.** DB 계정에서 `approval_audit`의 UPDATE·DELETE 권한을 빼야 합니다. 위·변조 방지(해시 체인 등)는 없습니다.
- **거절 사유는 쓴 글 그대로 감사 기록에 남습니다(200자까지).** 사유에 개인정보를 쓰면 그대로 저장됩니다. 보관 기간이나 삭제 기능도 없습니다.
- **내용 지문은 값을 숨기는 장치가 아닙니다.** 내용의 후보가 적으면(예: 금액 몇 가지) 하나씩 지문을 만들어 보고 맞힐 수 있습니다.
- 승인 위임, 병렬 승인(여러 명 중 N명), 알림, 화면은 없습니다. 승인된 요청(`APPROVED`)은 기한 없이 남습니다.
- 테스트는 H2(인메모리)에서만 돌립니다. 다른 DB의 동시성 동작은 확인하지 않았습니다.

## 테스트

`mvn -B verify`로 core와 example 두 모듈을 모두 돌립니다. CI(`.github/workflows/ci.yml`)도 같은 명령입니다.

- `TransitionsTest`: 상태 8개의 모든 (from, to) 64쌍. 되는 8쌍과 안 되는 56쌍을 코드의 표와 따로 적어 비교
- `ApprovalServiceTest`: 두 단계 승인 후 실행, 자기 승인 막기와 설정으로 끄기, 역할, 단계 건너뛰기·되풀이, 거절 권한, 승인 전 실행, 두 번 실행, 업무 코드 예외와 `Error`(`FAILED`), 트랜잭션 안에서 부른 실행 거절, 너무 긴 이름 거절, 승인 뒤 내용 바뀜, 바뀐 뒤 되돌려도 정상, 만료 경계(기한 1ms 전/정각), 읽기는 쓰지 않음, 정리 작업, 감사 기록에 원문이 없음, 감사 기록과 저장된 상태가 어긋나지 않음
- `ConcurrencyTest`: 20개 스레드가 동시에 실행(업무 코드 1번만), 동시에 같은 단계 승인(1명만 성공), 승인과 거절이 동시에 올 때
- `LogTest`: 실패 로그에 원인 클래스·SQLState·줄 번호가 있는지, 결과를 못 적었을 때, 같은 `FORBIDDEN`의 이유 구분, 되돌려진 승인, 사람·내용·예외 메시지가 로그에 없는지
- `OrderFlowRestTest`: 신청부터 실행·이력까지, 응답 코드 200/201/400/403/404/409/410, 수정 뒤 실행 시 무효
