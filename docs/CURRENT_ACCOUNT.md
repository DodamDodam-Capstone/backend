# 현재 계정·앱 진입 상태 조회

[SCRUM-76](https://dodamdodam.atlassian.net/browse/SCRUM-76)의 구현 설명이다.
공통 계약은 [인증 API §6.6](p0/api/02-auth.md#operation-getcurrentaccount)와
[AccountView 스키마](p0/api/schemas/auth.md#schema-accountview)를 따른다.

## 요청과 응답

`GET /api/v1/auth/me`는 현재 유효한 `JSESSIONID`로 인증한다. GET이므로 CSRF 헤더와 요청 본문은 필요하지 않다.
브라우저는 `credentials: include`를 사용하며, 인증되지 않은 요청은 로그인 화면으로 302 이동하지 않고 401을 받는다.

성공은 HTTP 200과 `data` 아래 다음 5개 필드다. nullable 필드도 생략하지 않는다.

| 필드 | 의미 |
| --- | --- |
| accountId | 현재 로그인 계정 UUID |
| email | 정규화된 유효 ASCII 이메일, 최대 254자 |
| childId | 현재 계정의 아이 UUID. 미등록이면 null |
| hasPin | 현재 계정에 PIN이 설정되어 있는지. 보호자 잠금 여부와 별개 |
| guardianUnlockedUntil | 현재 문맥과 PIN 버전에서 유효한 보호자 확인 기한. 잠김·만료·버전 불일치면 null |

모든 응답은 `X-Request-ID`와 `Cache-Control: no-store`를 유지한다. 기존 필터가 로그인 쿠키와 응답 직전
실제 세션 유효성을 관리한다. 조회는 보호자 권한을 생성하거나 기한을 연장하지 않는다.

## 상태별 성공 예시

아래 이메일·UUID는 설명용 합성 값이다. 보호자 시각은 예시의 요청 시점보다 미래라고 가정한다.

### 1. 아이 등록 전

```json
{
  "data": {
    "accountId": "11111111-1111-4111-8111-111111111111",
    "email": "guardian@example.com",
    "childId": null,
    "hasPin": false,
    "guardianUnlockedUntil": null
  }
}
```

FE는 아이 등록 흐름으로 이동한다. 별도 `hasChild` 필드를 추가하지 않는다.

### 2. 아이 등록 후, PIN 설정 전

```json
{
  "data": {
    "accountId": "11111111-1111-4111-8111-111111111111",
    "email": "guardian@example.com",
    "childId": "22222222-2222-4222-8222-222222222222",
    "hasPin": false,
    "guardianUnlockedUntil": null
  }
}
```

### 3. PIN 설정 후, 보호자 잠금

```json
{
  "data": {
    "accountId": "11111111-1111-4111-8111-111111111111",
    "email": "guardian@example.com",
    "childId": "22222222-2222-4222-8222-222222222222",
    "hasPin": true,
    "guardianUnlockedUntil": null
  }
}
```

잠긴 상태도 정상 조회다. 이 요청에서 보호자 확인을 강제하거나 403을 반환하지 않는다.

### 4. 현재 문맥의 보호자 확인 유효

```json
{
  "data": {
    "accountId": "11111111-1111-4111-8111-111111111111",
    "email": "guardian@example.com",
    "childId": "22222222-2222-4222-8222-222222222222",
    "hasPin": true,
    "guardianUnlockedUntil": "2026-11-17T16:30:00+09:00"
  }
}
```

표시 시각은 KST 초 정밀도다. 실제 DB 기한보다 길어지지 않게 소수초를 내리며,
내린 표시 기한도 이미 지났다면 null을 반환한다.

### 5. 보호자 확인 만료 또는 PIN 재설정으로 기존 버전 무효

```json
{
  "data": {
    "accountId": "11111111-1111-4111-8111-111111111111",
    "email": "guardian@example.com",
    "childId": "22222222-2222-4222-8222-222222222222",
    "hasPin": true,
    "guardianUnlockedUntil": null
  }
}
```

다른 로그인 문맥의 보호자 확인도 상속하지 않는다. 일반 로그인까지 무효가 되었으면 이 예시 대신 401을 반환한다.

## 프로필 선택과 등록 결과 확인

[SCRUM-81](https://dodamdodam.atlassian.net/browse/SCRUM-81)의
[`GET /api/v1/children`](p0/api/03-children.md#operation-listchildren)은 로그인한 계정의 아이만 조회한다.
본문·계정 ID·아이 ID·PIN·CSRF 헤더 없이 같은 세션 쿠키로 요청한다.
미등록이면 `200 {"data":{"items":[]}}`, 등록 후에는 `items`에
[ChildView](p0/api/schemas/children.md#schema-childview) 한 개가 들어간다.
아이마다 `childId`, `name`, `nickname`, `birthDate`, `gender`, `interests`, `characterId`, `createdAt`만 반환한다.

| 상태 | 목록의 `items` | 계정의 `childId` | `hasPin` | `guardianUnlockedUntil` |
| --- | --- | --- | --- | --- |
| 등록 전, PIN 미설정 | 빈 배열 | null | false | null |
| 등록 후, PIN 미설정 | 1명 | 목록과 동일 | false | null |
| PIN 설정 후 잠김 | 1명 | 목록과 동일 | true | null |
| 현재 로그인에서 PIN 확인 유효 | 1명 | 목록과 동일 | true | 기존 확인 기한 |
| 확인 만료·PIN 버전 불일치·다른 로그인에서만 확인 | 1명 | 목록과 동일 | true | null |

보호자를 선택하면 PIN 미설정 시 이메일 재인증과 최초 설정을 거친 뒤 별도로 PIN을 확인한다.
`hasPin`은 설정 여부만 나타낸다.

[P0의 아이 홈 진입 절차](p0/api/09-diagrams.md#section-13-4)는 새로 아이를 등록한 경우와
기존 아이를 선택한 경우에 모두 적용한다. 아이 화면으로 전환하기 전에
[`POST /api/v1/guardian/lock`](p0/api/04-guardian.md#operation-lockguardian)의 204 응답을 확인한다.
두 GET은 보호자 권한이나 미사용 PIN 인증을 해제하지 않는다.

두 GET 사이에도 다른 탭에서 등록을 마칠 수 있다. [등록 결과 복구](https://github.com/DodamDodam-Capstone/frontend/pull/69) 시
같은 계정의 최신 응답을 대조하고 등록 POST를 자동으로 재전송하지 않는다.

| 등록 결과 | 확인 절차 |
| --- | --- |
| 201 | 생성된 아이 ID와 최신 `/auth/me`의 `childId`가 일치하면 등록 성공으로 확인한다. |
| 409 또는 응답 유실 후 목록에 아이가 있음 | 목록의 아이 ID와 최신 `/auth/me`의 ID를 대조한다. 세션이 만료됐다면 같은 계정으로 다시 로그인해 조회한다. |
| 전송 실패·5xx 이후 사용자가 재조회한 목록이 비어 있음 | 해당 요청이 끝난 뒤 시작한 조회이고 최신 `/auth/me`도 `childId=null`일 때만 입력을 유지한 채 등록 재개를 허용한다. |
| 409 뒤 빈 목록, ID 불일치, 이전 계정의 늦은 응답 | 등록을 다시 열지 않고 현재 계정의 상태를 재확인한다. |

## 아이 모드로 전환할 때

[SCRUM-98](https://dodamdodam.atlassian.net/browse/SCRUM-98)의 잠금은 현재 로그인에만 적용된다.
아이를 선택하거나 보호자 영역 전체에서 아이 모드로 나갈 때 이전 기록을 먼저 숨긴다.
세션과 CSRF 쿠키를 유지하고 `GET /api/v1/auth/csrf`에서 받은 값을 `X-XSRF-TOKEN` 헤더에 넣어
`POST /api/v1/guardian/lock`을 보낸다. 본문은 0바이트로 두고 Content-Type은 생략할 수 있다.
`{}`나 공백도 보내지 않는다. 보호자 내부 이동이나 PIN 이메일 재인증 중에는 일괄 호출하지 않는다.

| 응답 | 화면에서 할 일 |
| --- | --- |
| 204, 본문 없음 | 아이 홈으로 이동한다. PIN 미설정·이미 잠김·반복 요청도 같은 응답이다. |
| 400 `VALIDATION_FAILED`, 413 `REQUEST_TOO_LARGE`, 415 `UNSUPPORTED_MEDIA_TYPE` | 요청 본문을 제거하고 잘못 지정한 Content-Type을 수정한다. |
| 401 `AUTHENTICATION_REQUIRED` | 로그인을 복구하고 현재 계정과 전환 대상을 다시 확인한다. |
| 403 `CSRF_INVALID` | CSRF를 다시 발급받고 전환 의사를 확인한 뒤 다시 시도한다. |
| 429 `RATE_LIMITED` | `Retry-After`에 지정된 초만큼 기다린다. |
| 503 `AUTH_STATE_UNAVAILABLE` 또는 응답 유실 | 기록을 숨긴 채 전환을 보류한다. 현재 계정을 다시 확인한 뒤 사용자가 잠금을 재시도한다. |

실패 시 아이 화면으로 넘어가지 않는다. 이전 요청을 뒤늦게 자동 재전송하면 그사이 새로 발급한
PIN 설정·재설정 인증번호와 토큰도 폐기된다. `guardianUnlockedUntil=null`만으로 잠금 완료를 판단할 수 없다.

성공 직후 같은 쿠키로 `GET /api/v1/auth/me`를 호출하면 `accountId`, `childId`, `hasPin`은
그대로이고 `guardianUnlockedUntil`은 null이다. 본인 기록 목록·검색·상세는 PIN을 다시 확인할 때까지
403 `GUARDIAN_UNLOCK_REQUIRED`로 거부된다. 같은 로그인 문맥을 공유하는 탭의 이후 요청에도 적용된다.
별도 로그인과 진행 중인 아이 대화는 유지된다.

[SCRUM-147](https://dodamdodam.atlassian.net/browse/SCRUM-147)은 보호자 영역 이탈과 실패 시 화면 차단,
[SCRUM-133](https://dodamdodam.atlassian.net/browse/SCRUM-133)은 신규 등록 후 홈 진입,
[SCRUM-151](https://dodamdodam.atlassian.net/browse/SCRUM-151)은 실제 서버에서 잠금 후 기록 접근을 확인한다.

## 오류와 확인 방법

| HTTP / code | 조건과 FE 처리 |
| --- | --- |
| 401 AUTHENTICATION_REQUIRED | 세션 없음·만료·폐기·계정 버전 불일치·계정/문맥 불일치. 인증 상태 정리 및 로그인 안내 |
| 429 RATE_LIMITED | 전역 요청 제한. `Retry-After`에 지정된 초만큼 기다린 뒤 조회 |
| 500 INTERNAL_ERROR | 인증 성공 후 아이 목록의 업무 DB 조회 실패 |
| 503 AUTH_STATE_UNAVAILABLE | 두 GET의 인증 저장소 장애 또는 `/auth/me`의 계정·아이·PIN 상태 확인 실패 |

5xx는 조회 결과를 확인할 수 없는 상태다. 로그인과 입력을 유지하고 조회를 다시 시도한다.

로그인 없이 `curl -i http://localhost:8080/api/v1/auth/me`로 401과 공통 오류 헤더를 확인할 수 있다.
성공 응답은 이미 생성된 유효 로그인 세션으로 확인한다. 이메일 로그인 API 자체는 SCRUM-78 범위이며,
자동화 검증은 테스트 전용 PostgreSQL·JDBC 세션을 사용한다. 공개 테스트 로그인 경로는 추가하지 않는다.

```sh
./gradlew test --tests '*CurrentAccountRepositoryTests' --tests '*CurrentAccountServiceTests' --tests '*CurrentAccountHttpTests' --no-daemon --console=plain
./gradlew clean check --no-daemon --console=plain
```

## 코드와 조회 경계

- [AuthMeController](../src/main/java/com/dodamdodam/backend/auth/api/AuthMeController.java): 기존 세션 인증 → 서비스 → 성공 envelope.
- [CurrentAccountService](../src/main/java/com/dodamdodam/backend/auth/application/CurrentAccountService.java): 공통 세션·보호자 판정, KST 표시와 출력 검증.
- [CurrentAccountRepository](../src/main/java/com/dodamdodam/backend/auth/infrastructure/CurrentAccountRepository.java): 4개 테이블을 한 SQL로 읽고 DB 장애를 인증 상태 503으로 변환.
- [AccountView](../src/main/java/com/dodamdodam/backend/auth/dto/AccountView.java): 외부에 공개할 5개 필드만 전달.

업무 데이터는 읽기 전용이며 비밀번호·PIN 해시를 조회하지 않는다. 세션 프레임워크의 저장과 쿠키 갱신은 기존 정책을 따른다.
응답은 조회 시점의 화면 이동용 상태다. 실제 보호자·아이·대화 API는 수행 시 자신의 권한을 다시 검증하며,
이 응답을 새 권한 증명으로 사용하지 않는다. 신규 migration이나 OAuth·Supabase 연결은 포함하지 않는다.
