# 아이 홈·대화 시작·이어하기·종료·발화 저장과 보호자 기록 구현 계약

SCRUM-85의 아이 Home, SCRUM-86의 공통 대화 기반과 SCRUM-88의 내부 발화 저장, SCRUM-101의 이어하기, SCRUM-102의 종료와 SCRUM-108의 보호자 기록 조회를 후속 API·AI·기록·worker 작업이 재사용하기 위한 인계서다.
현재 구현·검증한 기능과 후속 작업의 책임을 함께 관리한다. SCRUM-217 개인화 문서 저장 계약은 §15, SCRUM-87 음성 발화 접수와 P0 Mock 연동은 §16을 따른다.

## 1. 기준과 구현 지도

- SCRUM-108의 보호자 기록은 [기록 API §6.15~6.16](p0/api/05-records.md)을 따른다. §14에서 SQL 변경 전후와 연동 조건을 확인한다.

- SCRUM-102의 종료 API와 응답 보호는 `0e9cc49` 기준이다. 요청과 FE 연동 절차는 §5를 따른다.
- SCRUM-101은 `feature/SCRUM-101-conversation-resume`의 운영 코드 `1541afd`를 기준으로 검증했다. 2026-12-20 KST 검증 범위는 §13에 기록했다.
- SCRUM-85의 `feature/SCRUM-85-child-home` 기준 커밋은 `1fb0129`다. 2026-11-20 KST 당시 구현·최종 검증 기록은 §12에 보존한다.
- 계약 원본: [홈·대화 API §7.1·§7.2·§7.7·§8](p0/api/06-conversations.md), [음성·비동기 API](p0/api/07-voice.md), [대화 JSON 스키마](p0/api/schemas/conversations.md), [공개 읽기 모델 JSON 스키마](p0/api/schemas/records.md), [공통 API](p0/api/01-common.md), [ERD §5·§8·§12.2](p0/Integrated_ERD_Design.md), [확정 결정](p0/Decision_Record.md).
- 공개 통합 API/OpenAPI v3.1을 유지하며 내부 저장 구조는 ERD를 따른다. 미확정 정책은 각 기준 문서의 상태를 따른다.
- SCRUM-86 당시 기준은 HEAD `10e0053a70f1f6bb3e1628dc56373c92da3ba131`·2026-11-11이며 §8에 당시 검증을 보존한다.
- SCRUM-88 내부 발화 접수는 §9, 결과 저장·조건부 만료는 §10, PostgreSQL 검증 근거는 §11을 따른다.
- SCRUM-88 당시 코드 기준은 HEAD `46851097a4a25b044c3431089d77c86560af0b00`·2026-11-17이며 §11의 검증 기록을 보존한다.

| 구현 위치 | 제공하는 계약 |
| --- | --- |
| [ChildHomeController](../src/main/java/com/dodamdodam/backend/home/api/ChildHomeController.java) | Home GET·인증/UUID/소유권·200 data envelope·성공 표식 |
| [ChildHomeService](../src/main/java/com/dodamdodam/backend/home/application/ChildHomeService.java) | `getHome`의 잠금·조건부 정리·현재 시간/상태/연결 재검사 |
| [ChildHome](../src/main/java/com/dodamdodam/backend/home/dto/ChildHome.java) | 공개 7필드·nickname 인사·KST 등록일 포함 계산·availability·고정 메뉴 |
| [ChildHomeResponseFilter](../src/main/java/com/dodamdodam/backend/home/api/ChildHomeResponseFilter.java) | Home GET·HEAD 응답 재검사·별도 Tx의 최신 Home 조회·공통 인증 오류 연결 |
| [ConversationController](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationController.java) | 시작·이어하기·종료 요청, 공통 접근 검증과 응답 보호 표식 |
| [ConversationResumeService](../src/main/java/com/dodamdodam/backend/conversation/application/ConversationResumeService.java) | `resume`으로 당일 ACTIVE를 복원하고 `verifyResumeResponse`로 전송 직전 연결과 권한을 재검사 |
| [ConversationActionResponseFilter](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationActionResponseFilter.java) | 이어하기·종료 본문 0바이트 검사, 전송 직전 권한 확인과 종료·발화 응답 교체 |
| [VoiceTurnController](../src/main/java/com/dodamdodam/backend/conversation/api/VoiceTurnController.java) | 로그인·multipart 검증과 발화 접수 진입점, 전송 직전 검증 표식 |
| [ConversationEndService](../src/main/java/com/dodamdodam/backend/conversation/application/ConversationEndService.java) | `end`로 종료를 요청하고 `currentReceipt`로 응답 직전 상태와 권한을 확인 |
| [EndConversationResult](../src/main/java/com/dodamdodam/backend/conversation/dto/EndConversationResult.java) | 종료 대기와 완료 시 공개할 필드 |
| [ResumeConversationResult](../src/main/java/com/dodamdodam/backend/conversation/dto/ResumeConversationResult.java) | 전체 공개 발화와 같은 목록에서 추출한 `processingTurnId` |
| [ConversationService](../src/main/java/com/dodamdodam/backend/conversation/application/ConversationService.java) | `create`, `verifyStartResponse`, 생성·멱등성·최종 업무 상태 검사 |
| [ConversationRepository](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/ConversationRepository.java) | DB 시각·시작 키/미종료 조회·부분 UNIQUE 대응·대화/link 저장·`ensureResumeLink` |
| [ConversationStartResponseFilter](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationStartResponseFilter.java) | 실제 전송 전 재검사·실패한 성공 응답 제거 |
| [ConversationClosureCoordinator](../src/main/java/com/dodamdodam/backend/conversation/application/ConversationClosureCoordinator.java) | 재사용 가능한 최초 종료 경계·drain·ENDED 확정 |
| [ConversationClosureRepository](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/ConversationClosureRepository.java) | 조건부 timeout/종료 갱신·요약 입력 판정·복구 links |
| [TurnAcceptanceService](../src/main/java/com/dodamdodam/backend/conversation/application/TurnAcceptanceService.java) | `accept`의 발화 접수·멱등성·순번 저장, 커밋 후 `Acceptance.newlyAccepted`·`completionPermit` 반환 |
| [ConversationTurnRepository](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/ConversationTurnRepository.java) | `findRequestForUpdate`, `findForUpdate`, `hasProcessingForUpdate`, `nextSequence`, `insertProcessing`, `completeProcessing`, `lockAcceptedContext`, `listResumeTurns` |
| [TurnResultService](../src/main/java/com/dodamdodam/backend/conversation/application/TurnResultService.java) | `succeed`, `fail`, `expireOverdue`의 조건부 결과/ACTIVE 만료·공통 종료 정리 연결 |
| [AllowedTextPolicy](../src/main/java/com/dodamdodam/backend/conversation/application/AllowedTextPolicy.java) | `select`로 필드별 허용 여부를 판정하고 외부에서 생성할 수 없는 AllowedText 반환 |
| [GuardianConversationRepository](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/GuardianConversationRepository.java) | 보호자 ENDED 목록·검색의 KST 범위와 대화별 발화 조회, 소유권·상세와 순번 커서 |
| [ConversationView](../src/main/java/com/dodamdodam/backend/conversation/dto/ConversationView.java), [TurnView](../src/main/java/com/dodamdodam/backend/conversation/dto/TurnView.java) | 공개 읽기 모델 11/10필드·명시 NULL·KST 초 정밀도. 요청 키/해시/기한/세션을 TurnView에서 제외 |
| [TurnProcessingProperties](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/TurnProcessingProperties.java) | 기본값 없는 `processingTimeout` 설정과 양수·마이크로초 정밀도 검증 |
| [V6 migration](../src/main/resources/db/migration/V6__create_conversation_tables.sql) | 공통 3개 테이블의 전체 v3.1 스키마 |
| [ChildRepository](../src/main/java/com/dodamdodam/backend/child/infrastructure/ChildRepository.java), [ChildPersonalizationDocument](../src/main/java/com/dodamdodam/backend/child/dto/ChildPersonalizationDocument.java), [V10 migration](../src/main/resources/db/migration/V10__add_personalization_document.sql) | §15 내부 개인화 문서 조회·NULL 구분·원자적 조건부 교체 |

[SCRUM-88](https://dodamdodam.atlassian.net/browse/SCRUM-88)의 2026-11-12 책임 분리 댓글에 따라,
V6 전체 테이블·FK/UNIQUE/CHECK/부분 UNIQUE와 공통 시작·종료 조정은 SCRUM-86의 선행 구현이다.
SCRUM-88은 기존 모델·Enum·DTO·허용 정책의 정합성을 맞추고 발화 접수·조건부 결과·ACTIVE 만료·관련 시험을 구현했다.
공통 종료 SQL은 재사용하며 `ConversationClosureRepository.expireProcessing`은 영향 행 수를 반환하도록 확장했다.
공통 스키마·종료 조정기를 중복 생성하거나 기존 V1~V6를 수정하지 않았다.

## 2. 대화 시작 API

`POST /api/v1/children/{childId}/conversations`

기존 로그인 쿠키와 `X-XSRF-TOKEN`을 사용하며, Content-Type은 `application/json`이다.
[StartConversationRequest](../src/main/java/com/dodamdodam/backend/conversation/dto/StartConversationRequest.java)는
`clientRequestId` UUID 문자열 하나만 받는다. 경로 childId도 완전한 36자리 UUID로 검사한다.
null·축약형·공백·타입 강제 변환·미정의 필드는 허용하지 않는다. 계정·보안 문맥은 서버에서 얻는다.

```json
{
  "clientRequestId": "22222222-2222-4222-8222-222222222222"
}
```

성공 응답은 [StartConversationResult](../src/main/java/com/dodamdodam/backend/conversation/dto/StartConversationResult.java)의 다섯 필드만 `data`로 감싼다.
DB 시각은 같은 순간을 KST `+09:00`, 초 정밀도로 변환해 공개하며 DB의 마이크로초 정밀도는 유지한다.
내부 `StartOutcome.created`와 인증·저장소 객체는 공개하지 않는다.

```json
{
  "data": {
    "conversationId": "33333333-3333-4333-8333-333333333333",
    "status": "ACTIVE",
    "startedAt": "2026-10-03T08:00:00+09:00",
    "serviceDate": "2026-10-03",
    "scheduledEndAt": "2026-10-04T00:00:00+09:00"
  }
}
```

### 상태·멱등성·오류

아래 업무 판정은 인증·구조·소유권 확인과 아이 잠금 이후에 수행한다.
필요한 종료 정리를 거친 뒤 이용시간을 먼저 검사하고, 기존 시작 키를 다른 미종료 대화보다 먼저 판단한다.

| 조건 | 응답 |
| --- | --- |
| 새 키, 미종료 없음 | 201, 새 conversationId와 현재 문맥 link 생성 |
| 동일 키, 당일 ACTIVE, 현재 문맥의 기존 link 있음 | 200, 최초 ID/시작/예정 종료 시각 그대로 반환 |
| 동일 키, 당일 ACTIVE, 현재 문맥 link 없음 | 403 CHILD_SESSION_REQUIRED. link를 자동 추가하지 않음 |
| 동일 키 CLOSING 또는 다른 키의 미종료 CLOSING | 409 CONVERSATION_CLOSING |
| 동일 키 ENDED | 409 CONVERSATION_ENDED. 이후 다른 ACTIVE가 생겨도 이 키로 새 행을 만들지 않음 |
| 다른 키 ACTIVE 존재 | 409 ACTIVE_CONVERSATION_EXISTS, `error.activeConversationId` 포함 |
| KST 00:00 이상 08:00 미만 | 403 SERVICE_HOURS_CLOSED. start의 키·상태·link 판정보다 우선 |

당일 ENDED 및 이전 요약 PENDING은 새 키의 시작을 막지 않는다. 화면 이탈·새로고침은 대화를 종료하거나 새로 생성하지 않는다.
현재 문맥이 이미 연결된 ACTIVE의 재전송만 복구하며, 새 로그인은 §13의 명시적 이어하기로 현재 문맥을 연결한다.

201에만 `Location: /api/v1/children/{childId}/conversations/{conversationId}`를 추가한다.
200과 오류에는 Location을 추가하지 않는다. Location이나 ACTIVE 충돌 ID는 세션 연결·기록 조회 권한을 부여하지 않는다.
공통 오류는 `error.code/message/requestId/fields`, 검증 항목이 없으면 fields=`[]`이며,
ACTIVE 충돌에만 `activeConversationId`가 추가된다. requestId는 서버 `X-Request-ID`와 일치하고 `no-store`를 유지한다.

전송 형식 → CSRF → 로그인 → 구조 → 소유권 → 업무 판정 순서를 재사용한다.
비로그인 401, CSRF 누락/불일치 403, 미존재/타인 아이 404, 잘못된 JSON·UUID·추가 필드 400이다.
[Part2ContentTypeGuardFilter](../src/main/java/com/dodamdodam/backend/global/web/Part2ContentTypeGuardFilter.java)는 시작 POST에서 JSON·생략/UTF-8 charset을 허용하며 미지원/누락 형식은 415로 거부한다.
시작 컨트롤러의 MVC 미디어 타입 예외도 [전용 처리기](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationMediaTypeExceptionHandler.java)가 415로 처리한다.
Part 1의 크기 제한을 Part 2에 적용하지 않는다. 미확정 413 및 공통 429의 상태는 §7에 구분한다.

### 응답 직전 재검사

1. Controller가 생성/재전송 성공 후 검증된 로그인 문맥·childId·시작 키·반환 대화 ID를 요청 표식으로 남긴다.
2. `ConversationStartResponseFilter`는 Security 위임 필터 order+1(기본 -99)에 한 번 등록된다. 보안 체인의 하위 실행 중이므로 현재 인증 문맥을 재사용한다.
3. 요청의 로그인 문맥과 세션 ID를 확인하고 성공 본문을 보관한다. Spring Session 저장과 쿠키 갱신이 끝난 뒤 `ConversationService.verifyStartResponse`를 호출한다.
4. 생성과 분리된 업무 Tx에서 같은 상위 잠금 순서로 **해당 키와 반환 ID의 대화만** 다시 읽고, 필요한 종료 정리·현재 DB 시각·상태·link를 확인한다. 자녀·대화 잠금 뒤와 종료 정리 중에도 저장 세션을 검사한다. 세션이 삭제됐으면 이 Tx의 정리를 롤백하고 401을 반환한다. 성공 전에는 저장 세션을 `FOR KEY SHARE`로 잠가 재확인한다. 새 대화나 암묵적 link를 생성하지 않는다.
5. 실패하면 아직 전송하지 않은 성공 본문·Content-Length·Location·JSESSIONID 갱신 쿠키를 제거한다. requestId·no-store·CORS는 보존한다. 업무 오류는 기존 처리기로 403/404/409/500, 인증 무효/확인 장애는 기존 외곽 필터로 401/503 처리한다.

이미 커밋된 생성 Tx는 응답 거부로 되돌리지 않는다. 원래 대화가 종료된 사이 새 ACTIVE가 생겨도 새 대화 정보를 대신 반환하지 않는다.
이 보호는 현재 시작 API의 동기 201/200에 한정된다. Part 1·다른 Part 2 경로·400 이상 오류 응답은 재검사하지 않는다.
후속 API가 자동으로 이 필터의 보호를 받는다고 가정하지 않는다. 이미 전달한 바이트의 회수나 DB와 네트워크의 원자 커밋을 보장하지 않는다.
필터 전체 순서는 [개발환경 §10.6](DEVELOPMENT_SETUP.md#106-필터-실행-순서와-변경-기준)을 따른다.

## 3. DB 스키마와 소유 범위

Flyway의 기존 V1~V5 이력을 유지하고 V6를 적용한다. V6의 직접 FK 참조는
[V2의 session_security](../src/main/resources/db/migration/V2__create_accounts_and_session_security.sql)와
[V4의 children](../src/main/resources/db/migration/V4__create_children.sql)이다. 두 선행 테이블은 V2의 accounts를 참조한다.
세 테이블의 DDL·인덱스를 통합 ERD §12.2와 주석/공백을 제외해 비교했으며 모두 일치했다.
대화 세 테이블의 전체 컬럼/SQL은 V6와 ERD를 기준으로 하며 적용된 migration을 수정하지 않는다. children의 전체 구조는 V4·V10과 [ERD §3.3](p0/Integrated_ERD_Design.md#33-children), 개인화 문서의 사용 계약은 §15를 따른다.

| 테이블 | 현재 제공하는 키·제약 | 구현 책임 |
| --- | --- | --- |
| conversations, 18컬럼 | PK(id), children FK/RESTRICT. `uq_conversation_request(child_id, client_request_id)`. `uq_conversations_unended_child`: child_id WHERE ACTIVE/CLOSING. 일별 UNIQUE 없음 | SCRUM-86: 생성·시작 상태·공통 종료. 후속 Task는 같은 행의 수명주기 재사용 |
| conversation_turns, 14컬럼 | PK(id), conversations FK/RESTRICT. `(conversation_id, client_request_id)`와 `(conversation_id, sequence)` UNIQUE. `uq_turns_processing_conversation`: conversation_id WHERE PROCESSING | SCRUM-86: 전체 공통 스키마와 기존 PROCESSING 만료. SCRUM-88: 신규 발화 접수·저장·정상/실패 결과·허용 텍스트 |
| conversation_session_links, 4컬럼 | `(session_security_id, conversation_id)` 복합 PK, session_security/conversations FK 모두 RESTRICT. conversation_id 조회 인덱스. 다중 적격 문맥 허용 | SCRUM-86: 시작 link·종료 복구기한. SCRUM-101: 명시 resume 연결. SCRUM-103: 기존 연결의 현재 복구 권한 판정 |

`session_security_id`는 `AuthenticatedSession.securityContextId`다. JSESSIONID나 Spring Session의 native ID를 넣지 않는다.
start는 최초 연결을 INSERT한다. resume은 계정·보안 문맥·자녀·대화 잠금 후 기존 연결을 확인한다.
연결이 없을 때만 `ensureResumeLink`가 `ON CONFLICT (session_security_id, conversation_id) DO NOTHING`으로 추가한다.
두 경로 모두 기존 `bound_at`과 `end_recovery_until`을 덮어쓰지 않는다. CLOSING과 ENDED에는 새 연결을 만들지 않는다.

| CHECK·서비스 제약 | 현재 구현 |
| --- | --- |
| conversations 이용시간 | 유한 service_date, 다음 KST 자정인 scheduled_end_at, 그날 08:00≤started_at<scheduled_end_at |
| conversations 상태 | ACTIVE의 종료 필드 NULL/NOT_STARTED, CLOSING의 경계·사유 필수/ended_at NULL, ENDED의 ended_at 필수 및 시각 순서 |
| 종료 경계 | MANUAL: started_at≤end_requested_at<scheduled_end_at. MIDNIGHT: end_requested_at=scheduled_end_at |
| 요약 상태 | NOT_STARTED/EMPTY/PENDING/READY/FAILED별 시각·오류·title/topic/summary의 NULL 조합. deadline>시작, 완료≥시작, READY 완료<deadline. 현재 READY/요약 FAILED 생성 서비스는 없음 |
| turns 요청·순번 | request_hash 소문자 hex64, sequence≥1, 시작 키와 별도인 발화 요청 키의 대화별 UNIQUE |
| turns visibility | OMITTED이면 텍스트 NULL, VISIBLE/REDACTED이면 nonnull. child/reply를 독립 검사 |
| turns 상태 | PROCESSING은 completed/error/두 텍스트 NULL 및 양쪽 OMITTED. SUCCEEDED는 completed 필수/error NULL, FAILED는 completed와 비어 있지 않은 error 필수 |
| turns 시각 | 유한 시각, processing_deadline_at>created_at, 완료≥created_at, SUCCEEDED 완료<deadline |
| links 시각 | bound_at과 nonnull end_recovery_until은 유한 시각. 소유 계정 일치·적격성·600초 산식은 서비스에서 검사 |

DB UNIQUE/FK/CHECK와 함께 권한·원래 deadline·허용 입력·모든 발화 terminal 등 교차 조건을 서비스가 보장한다.
`turn_audio_assets`는 이번 migration에 없으며 음성 자산/삭제는 후속 작업이다.
SCRUM-88은 기존 conversation_turns를 재사용하고 중복 CREATE migration이나 스키마 작업량을 추가하지 않는다.

## 4. 잠금·DB 시각·트랜잭션

기존 권한 잠금은 필요한 경우 `accounts → session_security → guardian_pins → email_verifications → PIN_FAILURE_ACCOUNT` 순이며 같은 종류의 다건은 ID 순이다.
현재 시작/응답 재검사는 `accounts → 현재 session_security → 소유 children → conversations → 필요한 turns/links` 순서를 사용한다.
아이 row의 SELECT FOR UPDATE로 같은 아이 시작을 직렬화한다. 조정기는 PROCESSING을 ID 순, links를 session_security_id 순으로 잠근다.

`ConversationRepository.currentTime()`은 `SELECT clock_timestamp()`를 실행한다.
아이/대화/link 잠금 대기 뒤 권한·시각을 다시 확인한다. 생성 직후 저장 중 자정 경과도 검사한다.
조정기는 대화 잠금 후, PROCESSING 잠금 후, link 잠금 후 종료 확정 전에 DB 시각을 다시 읽는다.
`now()`/CURRENT_TIMESTAMP, 클라이언트·AI 시각, JVM 시계로 이를 대체하지 않는다. endedAt은 DB 업무 판정 시각이며 물리 commit timestamp가 아니다.

| 호출·경계 | 반드시 유지할 동작 |
| --- | --- |
| `ConversationService.create(session, childId, request, sessionId)` | HTTP 진입에서 외부 업무 Tx 없이 호출. 잠금 대기 후 저장 세션을 다시 확인하고 종료 정리·대화·현재 link를 처리하며 `StartOutcome(result, created)` 반환 |
| 생성 업무 Tx | ACTIVE/NOT_STARTED, 종료·요약 결과 필드 NULL로 생성. serviceDate는 시작 KST 날짜, scheduledEndAt은 다음 KST 자정. link 저장 실패·저장 중 자정 경과·저장 장애는 같은 Tx 전체 rollback |
| 정상 시작 거부 | 종료 정리 뒤 시간외/상태 거부는 StartDecision으로 정리를 커밋한 다음 403/409를 전달. 예외 변환 때문에 정리를 되돌리지 않음 |
| 시작 키 재전송과 발화의 자정 경합 | 기존 대화가 연결 잠금 대기나 발화 저장 중 예정 종료 시각에 도달하면 해당 요청의 쓰기와 잠금을 먼저 롤백한다. `ConversationAccessTransaction`이 별도 트랜잭션에서 권한을 다시 확인하고 공통 조정기의 `OBSERVE`를 커밋한 뒤 최초 거부를 전달한다. |
| `verifyStartResponse(...)` | 생성 Tx 이후 응답 필터가 호출. 새 Tx로 반환 대상만 검사하고 필요한 정리 수행. 정상 종료 정리의 403/409는 정리 커밋 후 전달하며 생성 Tx는 보존 |
| 종료 조정 Tx | 최초 경계·기한 만료·ENDED·요약 접수·복구기한은 함께 성공/rollback. 내부 조정은 caller Tx에 REQUIRED로 참여 |
| DB 최종 안전장치 | insertActive의 ON CONFLICT는 미종료 부분 UNIQUE만 지정. 충돌 시 실제 현재 상태 확인. 무관한 UNIQUE/FK/CHECK·저장 장애를 일괄 409로 바꾸지 않음 |

시작 서비스의 create/verifyStartResponse HTTP 호출부에는 외부 업무 Tx가 없다. 임의로 REQUIRED 외부 Tx에 감싸면 정상 거부의 커밋 의미가 달라질 수 있다.
발화 accept/succeed/fail/expireOverdue도 NEVER로 외부 업무 Tx를 거부하고 짧은 내부 TransactionTemplate에서 커밋한다(§9·§10).
잠금 조회와 종료 저장소는 기존 업무 Tx가 필수(MANDATORY)다. insertActive/insertLink를 호출자 Tx 밖에서 개별 호출해 원자성을 잃지 않게 한다.
Spring Session 저장·쿠키 갱신·외부 AI/파일 작업은 업무 DB Tx와 별도다. 외부 I/O 중 업무 잠금을 유지하지 않는다.

## 5. 공통 종료 조정기 사용법

공개 진입점은 `ConversationClosureCoordinator.reconcile(UUID accountId, UUID childId, UUID conversationId, Trigger trigger)`다.
`@Transactional` REQUIRED이며 이미 존재하는 caller Tx에 참여한다.

| 입력·반환 | 현재 의미 |
| --- | --- |
| accountId/childId/conversationId | 신뢰된 내부 ID. 소유 아이와 대상 대화를 확인하며 잘못된 조합은 404 |
| OBSERVE | 예정 자정 전 ACTIVE는 유지. 자정에 도달한 ACTIVE 또는 기존 CLOSING을 정리 |
| REQUEST_END | 자정 전 최초 종료를 MANUAL로 접수. 자정 이상이면 MIDNIGHT. 인증된 종료 서비스가 기존 연결을 확인한 뒤 호출 |
| ClosureResult.state | conversationId/status/scheduledEndAt/endRequestedAt/endReason/endedAt/summaryStatus의 내부 상태 |
| ClosureResult.endedNow | 최초 ENDED 전이 수행 여부. 외부 Tx 커밋 완료나 요약 AI 실행을 뜻하지 않음 |

사용자 경로의 로그인·CSRF·현재 연결 검사는 호출자가 선행해야 한다. 조정기가 이 검사를 대신하지 않는다.
독립 호출은 account → 소유 child → conversation → PROCESSING turns → links를 잠근다.
이미 같은 부모 잠금을 보유한 start 호출은 재사용한다. 반대로 conversation/turn만 먼저 잠근 뒤 조정기로 상위 잠금을 요청하면 역순 대기 위험이 있다.
후속 turn 완료·worker는 처음부터 정순서 Tx를 설계하거나 기존 Tx 종료 후 정순서의 별도 Tx에서 호출해야 한다.

### 종료 경계·PROCESSING·ENDED

1. 지난 날짜 ACTIVE를 발견하면 최초 경계가 없을 때 MIDNIGHT/end_requested_at=기존 scheduled_end_at으로 CLOSING 전이한다. 자정 전 REQUEST_END는 MANUAL/잠금 후 DB 시각이다.
2. 기존 MANUAL/MIDNIGHT 경계·사유는 재호출·자정 도달로 변경하지 않는다.
3. 실제 PROCESSING을 조회·잠그고 `now < processing_deadline_at`이면 원래 기한까지 CLOSING을 유지한다. start는 409로 막는다.
4. equality부터 `status='PROCESSING' AND completed_at IS NULL AND processing_deadline_at<=판정시각` 조건으로만 FAILED/AI_TIMEOUT 처리한다. 정상 완료된 terminal이나 원래 deadline을 덮어쓰지 않는다.
5. 모든 turn이 terminal이면 최초 ENDED에서 ended_at·PENDING/EMPTY·적격 links의 복구기한을 같은 Tx로 확정한다. 저장 실패는 모두 rollback한다.
6. ENDED 재호출은 기존 상태를 반환한다. 경계·ended_at·복구기한·요약 접수 시각을 연장하지 않는다. 정리 후 미종료가 없어야 새 키로 새 시작을 허용한다.

호출부는 start·응답 직전 재검사와 §10의 내부 결과 저장/조건부 만료다. timer/catch-up/sweep 실행자는 아직 없다.
OBSERVE는 자정 전 ACTIVE에서 즉시 반환하므로 일반 ACTIVE 발화 timeout worker를 대신하지 않는다.
일반 timeout을 위해 REQUEST_END를 사용해 대화를 수동 종료하지 않는다. §10의 expireOverdue가 조건부 만료 후 OBSERVE를 호출한다.

### PENDING/EMPTY와 요약 실행 경계

허용 요약 입력은 SUCCEEDED/FAILED 중 적어도 한쪽 텍스트가 nonnull이고 해당 visibility가 VISIBLE/REDACTED인 발화다.
FAILED의 허용 텍스트도 포함하고 반대편 OMITTED는 배제 사유가 아니다. 행 수·성공 수만으로 판정하지 않는다.
FE 고정 첫 인사는 turn/발화 수/요약 입력으로 저장하지 않는다. 필드별 저장·표시 허용 및 REDACTED 처리는 SCRUM-88의 기존 정책과 §10에서 처리한다.

| 입력 | 최초 ENDED에서 저장 |
| --- | --- |
| 빈 대화 또는 허용 입력 없음 | EMPTY. 요약 시각·오류·title/topic/summary 모두 NULL |
| 허용 입력 있음 | PENDING. summary_started_at=ended_at, summary_deadline_at=ended_at+명시 설정값. completed/error/세 텍스트는 NULL |

[ConversationClosureProperties](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/ConversationClosureProperties.java)는
`app.conversation.summary-processing-timeout` / `SUMMARY_PROCESSING_TIMEOUT`을 기본값 없이 요구한다.
누락·0·음수·마이크로초보다 세밀한 정밀도를 거부한다. 테스트 60초는 운영 정책이 아니다.
운영 수치와 AI 자료는 D13/D14 대기이며 [환경변수 설정](DEVELOPMENT_SETUP.md#6-환경변수와-비밀값)을 따른다.

실제 요약 AI 호출·READY/FAILED 결과 저장·요약 timeout/sweep는 미구현이다.
후속 요약 구현은 최초 전이 **커밋 이후** 실행 시도 계약을 start와 응답 재검사 경유 종료에도 연결해야 한다.
현재 create/verifyStartResponse는 ClosureResult로 AI 작업을 예약하지 않으므로 end/timer만 연결하면 이 경로의 PENDING을 빠뜨릴 수 있다.
외부 AI 호출의 exactly-once나 crash 후 자동 재시도를 현재 보장하지 않는다.

### 적격 links와 600초 복구

최초 ENDED 시 같은 아이 소유 계정, session_version 일치, 미폐기, 미만료인 session_security의 기존 links 중
`bound_at < 최초 end_requested_at`에만 `end_recovery_until = ended_at + 600초`를 저장한다.
경계 equality·이후 연결·타인 계정·폐기·만료·버전 불일치는 제외한다. 적격 연결은 여러 개이며 승자 1개로 제한하지 않는다.
기존 nonnull 기한과 ENDED 재호출은 갱신하지 않는다. 문맥 만료 시각에 맞춰 저장 기한을 새로 계산하거나 연장하지 않는다.

### SCRUM-102 종료 API와 FE 연동

1. [SCRUM-141](https://dodamdodam.atlassian.net/browse/SCRUM-141)에서 마치기를 확정하면 즉시 대화 내용과 재생 UI를 숨기고 녹음·재생을 중지한다. 일반 화면 이탈에는 종료 요청을 보내지 않는다.
2. 로그인 쿠키와 CSRF 쿠키·헤더를 포함해 `POST /api/v1/children/{childId}/conversations/{conversationId}/end`를 본문 0바이트로 보낸다. PIN과 시작 키는 필요 없다. 소유권과 최초 경계 전 기존 연결을 확인하며 새 연결은 만들지 않는다.
3. `202`의 `data`에는 `conversationId`, `status=CLOSING`만 있다. `Retry-After: 1`에 따라 1초 후 같은 요청을 반복한다. 발화 접수와 이어하기는 차단된다.
4. `200`의 `data`는 `conversationId`, `status=ENDED`, `endedAt`, `summaryStatus`만 포함한다. 재시도를 멈춘다. 요약이 PENDING이어도 이용 시간 안에 새 키로 같은 날 대화를 시작할 수 있다. 이전 요청 결과는 새 대화에 적용하지 않는다.
5. 이용 시간 밖에도 적격 연결은 종료를 확인할 수 있다. Home만으로 종료를 추정하지 않는다. 무효 로그인은 401, 유효 로그인에서 연결 부적격 또는 복구 기한 도달은 403이다. ENDED 확인은 `now < end_recovery_until`일 때만 허용한다.

필터는 쿠키 갱신 후 별도 트랜잭션에서 권한과 상태를 재조회한다. 그 사이 발화가 완료되면 202를 200으로 바꾸고 `Retry-After`를 제거한다. 종료 복구 기한에 도달하면 403을 반환하고 성공 본문과 갱신 쿠키를 제거한다. 최초 종료 커밋은 유지된다. 발화·음성·요약 본문은 반환하지 않는다.

`ConversationEndServiceTests`는 PostgreSQL 잠금 경합과 복수 로그인, `ConversationEndContractTests`는 자정·기한 동률·뒤늦은 결과·재시작 및 실제 HTTP 전송 지연을 검증한다. 실제 FE 화면, 음성 파일 처리, AI 공급자 연동은 이 검증에 포함되지 않는다.

## 6. 후속 Task별 구현 책임

| Task | 현재 재사용할 것 | 후속 구현·인수 대상 |
| --- | --- | --- |
| [SCRUM-85](https://dodamdodam.atlassian.net/browse/SCRUM-85) | §12 Home GET·현재 availability·접근 가능한 당일 ACTIVE ID·전송 전 재검사 | FE 홈 실제 연동. Home은 resume/end/receipt·주기 worker·AI 실행을 대신하지 않음 |
| [SCRUM-87](https://dodamdodam.atlassian.net/browse/SCRUM-87) | §16 multipart 접수·실제 음성 검증·최초 커밋 후 허용 문맥 조회·P0 Mock 단일 요청 | 실제 AI 서버 인증·연동 검증은 서버 제공 후 진행한다. 응답 매핑·임시 음성·상태 조회·자동 정리는 §16에서 담당 Task를 확인한다. |
| [SCRUM-88](https://dodamdodam.atlassian.net/browse/SCRUM-88) | 기존 V6·공개 모델·허용 정책·접수/결과/ACTIVE 만료 및 §11 경합 시험 구현·검증 완료 | 아래 후속 API·실제 AI·검색·운영 worker 연결을 해당 Task에 인계. 공통 스키마 중복 생성·중복 작업량 산정 금지 |
| [SCRUM-89](https://dodamdodam.atlassian.net/browse/SCRUM-89) | §16 기존 키·해시 선확인·신규 접수 재검사·PROCESSING 202·terminal 200·충돌 409 | 응답 유실·재시도 등 중복 제어의 나머지 인수 시나리오. 현재 접근과 응답 직전 검사를 적용하며 내부 반환값 전체를 직렬화하거나 AI를 재실행하지 않는다. |
| [SCRUM-101](https://dodamdodam.atlassian.net/browse/SCRUM-101) | §13 이어하기 API·현재 문맥 연결·전체 발화 복원·응답 직전 재검사 | SCRUM-137과 재로그인·새로고침·기존 처리 중 발화 추적·이전 대화 응답 무시를 브라우저에서 확인 |
| [SCRUM-102](https://dodamdodam.atlassian.net/browse/SCRUM-102) | §5 종료 POST·202→200·최초 경계와 발화 기한 보존·전송 직전 검사 | SCRUM-141 화면 연동 및 SCRUM-105 음성 자산 삭제 연동 |
| [SCRUM-103](https://dodamdodam.atlassian.net/browse/SCRUM-103) | 동일 종료 POST와 고정된 600초 복구 기한 | 응답 유실·비밀번호 변경·복수 기기·장시간 재시도 시나리오 인수 |
| [SCRUM-106](https://dodamdodam.atlassian.net/browse/SCRUM-106) | 저장된 발화 ID/요청 키·PROCESSING/SUCCEEDED/FAILED·공개 TurnView | ID/요청 키 GET·현재 소유권/연결/시간/ACTIVE/응답 직전 검사·HTTP 응답 조립. 기존 FOR UPDATE 조회는 접수/결과 업무용이며 읽기 API가 아님. GET 404만으로 미접수 확정·새 키/AI 재실행 금지 |
| [SCRUM-107](https://dodamdodam.atlassian.net/browse/SCRUM-107) | hasSummaryInput·허용 FAILED 입력·최초 ENDED의 PENDING/EMPTY·ClosureResult.endedNow·§15 조회/조건부 교체 | 허용 입력 조회·실제 요약 1회 시도·조건부 READY/FAILED·요약 기한 정리·§15의 요약 검증과 문서 조건부 교체 연결. Home/start/응답 재검사/결과/만료의 모든 ENDED 경유점 연결, AI 호칭은 nickname |
| [SCRUM-108](https://dodamdodam.atlassian.net/browse/SCRUM-108) | §14 보호자 기록 GET·부분 검색·페이지별 권한·공개 필드·기존 인덱스 활용 | Part 1과 추가 인덱스 보류 근거 검토, FE SCRUM-149·150·151 실제 연동 |
| [SCRUM-110](https://dodamdodam.atlassian.net/browse/SCRUM-110) | §10 expireOverdue·공통 종료 조정기·원래 deadline·terminal 불변 | 신뢰된 DB 후보 탐색·주기 sweep·재시작 catch-up·운영 worker. crash 후 AI 재시도 금지 |

API별 전송·인증·응답 보호를 직접 확인해야 한다. start의 전용 guard/응답 필터가 후속 경로에 자동 적용되는 것은 아니다.
재사용 항목은 현재 제공하는 내부 기능이며 후속 Task 전체를 완료했다는 의미가 아니다.
SCRUM-87에서 확정한 P0 입력과 기한은 §16을 따른다. 실제 AI 서버 인증·연동과 D17 운영 실행주기·배포/복구는 해당 인수 단계에서 확인한다.
후속 작업이 스키마나 종료 규칙을 확장하면 이 인계서를 함께 갱신하고 API/ERD와의 일치 여부를 확인한다.

## 7. 구현 상태와 남은 의존성

| 구분 | 코드 기준 현재 상태 |
| --- | --- |
| SCRUM-85 Home 구현·검증 | 최소 프로필·KST 날짜/시간·availability·현재 연결 ID·고정 메뉴·조건부 정리·성공 본문 재검사. 코드와 최종 실행 결과·미검증 범위는 §12 |
| SCRUM-86 공통 기반 구현 완료 | V6 공통 3개 스키마, 시작 입력/접근/시간/멱등성/동시성/원자성, 415, 시작 응답 직전 보호, 공통 종료 조정·PENDING/EMPTY·복구기한 |
| SCRUM-87 P0 Mock 구현·검증 | §16 음성 POST·PROCESSING 접수·허용 문맥·Mock 요청·기한 경계. 실제 AI 인증·연동은 미검증 |
| SCRUM-88 내부 저장 구현·검증 완료 | §9 원본 해시/멱등 접수/순번/PROCESSING/최초 커밋 문맥, §10 조건부 SUCCEEDED/FAILED·ACTIVE timeout·허용 텍스트·terminal 불변·종료 정리 연결·§11 PostgreSQL 제약/경합 시험 |
| SCRUM-101 이어하기 구현·검증 | §13 당일 ACTIVE 복원, 복수 로그인, 결과 저장·종료 경합, 실제 HTTP 응답 보호 |
| SCRUM-102 종료 구현·검증 | §5 기존 연결 종료·처리 중 발화 대기·내용 없는 종료 확인·실제 HTTP 응답 보호 |
| SCRUM-217 저장 기반 구현·검증 | §15 V10·내부 문서 조회·원자적 조건부 교체·PostgreSQL 검증. SCRUM-87은 Mock 요청에 조회를 사용하고, 요약 결과 연결은 SCRUM-107에 남음 |
| SCRUM-108 보호자 기록 구현·검증 | 로그인·소유권·PIN과 전송 전 재검사, ENDED 목록·상세·허용문 검색, KST 날짜·순번 커서, §14 성능 비교 |
| 후속 API·worker 미구현 | 실제 AI 연동·AI 결과 매핑·발화 상태 GET·timer/catch-up/sweep·요약 실행/timeout·음성 자산 전달과 삭제 |
| Part 2 413 | 발화 POST의 음성 업로드 제한은 §16의 `AUDIO_TOO_LARGE`를 따른다. Part 2 공통 JSON 크기 정책은 별도 결정 대상이다. |
| 공통 429 | 현재 `GlobalApiRateLimitFilter`가 Home·시작·이어하기·종료를 포함한 API/OAuth에 API_IP 300회/60초 예산을 별도 Tx로 예약. 초과 시 429 RATE_LIMITED·Retry-After. Home의 실제 HTTP 검증은 §12, 필터 순서는 개발환경 §10.6 |
| 실제 아이 등록·AI·운영 | 기존 캐릭터 목록 연결, 실제 AI 자료·운영 timeout/OAuth/HTTPS 등은 별도 기존 범위. 합성 fixture 테스트가 신규 사용자부터 전체 운영 흐름의 인수를 대신하지 않음 |

발화 POST도 전역 429의 공통 구현을 재사용한다.
이 의존성의 담당·완료 범위는 명시적으로 인계하며 정책·Part 1 코드를 문서 작업에서 임의 변경하지 않는다.
SCRUM-88의 내부 저장 구현 완료와 원격 PR의 CI·리뷰·병합/Jira 상태 전환은 구분한다.

## 8. SCRUM-86 당시 검증과 완료 기준

코드 HEAD `10e0053`에서 2026-11-11 아래 관련 테스트를 실행했다. JDK 25 및 기존 PostgreSQL `postgres:18.6-alpine` Testcontainers 구성을 사용했다.

```powershell
.\gradlew.bat test --tests 'com.dodamdodam.backend.conversation.*' --tests '*Part2JsonRequestGuardFilterTests' --tests '*Part1JsonRequestGuardTests' --tests '*CsrfLifecycleContractTests' --tests '*SecurityConfigTests' --tests '*CommonApiErrorContractTests' --tests '*LogoutContractTests' --tests '*ChildRegistrationContractTests' --no-daemon --no-build-cache --console=plain
```

**BUILD SUCCESSFUL: 17 suites / 572 tests / failures 0 / errors 0 / skipped 0**.
이 수치는 SCRUM-86 당시 결과다. SCRUM-88의 검증 기록은 §11, SCRUM-87의 검증 범위는 §16에 있다.

테스트 파일은 아래에서 바로 찾을 수 있다. 개수는 당시 XML 결과 기준이다.

| 테스트 위치 | 개수 | 증명 범위 |
| --- | ---: | --- |
| [ConversationSchemaTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/ConversationSchemaTests.java) | 170 | 깨끗한 스키마 Flyway·재실행·V5 업그레이드·실제 FK/CHECK/UNIQUE·같은 날 ENDED 다건 |
| [ConversationCreationContractTests](../src/test/java/com/dodamdodam/backend/conversation/api/ConversationCreationContractTests.java) | 70 | 실제 시작 계약·행 수·Location·HTTP 동시 요청·응답 유실 재요청·커밋 뒤 인증/시간/상태/연결/소유권/저장소 경합. 실제 Tomcat/HttpClient 자정·종료 검사 2개 포함 |
| [ConversationCreationTests](../src/test/java/com/dodamdodam/backend/conversation/application/ConversationCreationTests.java) | 23 | 생성/link rollback·KST·아이 잠금·대기 뒤 시간/상태·부분 UNIQUE·무관한 저장 오류 |
| [ConversationClosureCoordinatorTests](../src/test/java/com/dodamdodam/backend/conversation/application/ConversationClosureCoordinatorTests.java) | 27 | deadline equality·허용 FAILED 입력·경계/terminal 불변·다중 links·동시 조정·rollback·종료 후 재시작 |
| [ConversationStartResponseFilterTests](../src/test/java/com/dodamdodam/backend/conversation/api/ConversationStartResponseFilterTests.java) | 22 | stream/Writer/flush/미커밋 반환·성공 제거·기존 오류/다른 경로 보존·401/503 위임·필터 순서 |
| [ConversationStartContractTests](../src/test/java/com/dodamdodam/backend/conversation/api/ConversationStartContractTests.java) | 32 | 입력 검증 probe의 공통 보안·DTO 계약. 실제 저장 근거는 생성 테스트에서 확인 |
| [StartConversationDtoTests](../src/test/java/com/dodamdodam/backend/conversation/dto/StartConversationDtoTests.java) | 47 | UUID·필수/추가 필드·공개 JSON 필드/정밀도 |
| [ConversationServiceHoursTests](../src/test/java/com/dodamdodam/backend/conversation/domain/ConversationServiceHoursTests.java) | 14 | KST 08:00 포함·자정 제외·날짜 경계 |
| [ConversationClosurePropertiesTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/ConversationClosurePropertiesTests.java) | 8 | 기본값 없는 설정·양수/정밀도 |
| `Part2JsonRequestGuardFilterTests` (현재 [Part2ContentTypeGuardFilterTests](../src/test/java/com/dodamdodam/backend/global/web/Part2ContentTypeGuardFilterTests.java)) | 23 | JSON/UTF-8·415·본문 미소비·경로 격리·Part 1 크기 제한 미전용 |
| [ConversationMediaTypeExceptionHandlerTests](../src/test/java/com/dodamdodam/backend/conversation/api/ConversationMediaTypeExceptionHandlerTests.java) | 4 | MVC 미디어 타입 415·다른 컨트롤러 처리 보존 |
| 관련 기존 보안/자녀 테스트 6 suites | 132 | Part1JsonRequestGuard 33, CsrfLifecycle 7, SecurityConfig 13, CommonApiErrorContract 14, Logout 33, ChildRegistrationContract 32 |

동시성은 독립 Tx·Executor/latch·실제 pg_blocking_pids로 확인한다. 일부 시간 경계는 DB 시각 조회 반환값을 고정/이동한다.
실제 DB 시계 테스트는 한 Tx 안의 clock_timestamp 증가와 CURRENT_TIMESTAMP 고정을 별도로 확인한다.
기존 pg_sleep 두 곳은 실제 문맥 만료 도달과 20ms DB 시계 진행용이다. 실제 브라우저 여러 탭·다중 서버·AI·운영 네트워크 유실은 미검증이다.

| SCRUM-86 완료 기준 | 구현 위치 | 관련 테스트 | 충족 여부 |
| --- | --- | --- | --- |
| 공통 3개 테이블·FK/UNIQUE/CHECK·migration 재현성 | V6, 기존 V2/V4 FK | ConversationSchemaTests | 충족 |
| 로그인·CSRF·소유권·UUID/추가 필드·KST | Controller, Request DTO, ServiceHours, 기존 공통 서비스/필터 | Start/CreationContract, DTO, ServiceHours | 충족 |
| 새 키 201·동일 키 연결 ACTIVE 200·미연결 403 | Service.create/replay, Repository, Controller | CreationContract/CreationTests | 충족 |
| 다른 키 ACTIVE의 409+ID·CLOSING/ENDED 키 충돌 | Service.conflictFor, ConversationExceptionHandler, ActiveConversationExistsError | CreationContract | 충족 |
| 이전 날짜 정리·원래 deadline의 CLOSING 유지 | Service/Coordinator.reconcile | ClosureCoordinatorTests, CreationContract | 충족 |
| 당일 ENDED·요약 PENDING 뒤 새 시작 | Service, 미종료 부분 UNIQUE | Schema/Closure/CreationContract | 충족 |
| 두 탭·같은 키 응답 유실·잠금 대기 재판정·원자성 | Service/Repository/기존 Child row lock | CreationTests, CreationContract | 충족 |
| 응답 직전 로그인·시간·상태·link 재검사와 성공 제거 | ResponseFilter, Service.verifyStartResponse, Controller 표식 | ResponseFilterTests, CreationContract의 delayedResponseRechecksCommittedConversationBeforeSending/realHttpResponseDiscardsDelayedSuccessWithoutTruncatingError | 충족 |
| 최초 MANUAL/MIDNIGHT·조건부 AI_TIMEOUT·ENDED·PENDING/EMPTY·600초 기록 | ClosureCoordinator/ClosureRepository/ClosureProperties | ClosureCoordinatorTests, ClosurePropertiesTests | 충족: 공통 최소 기반 |
| 후속 Task 구현 계약 문서 | 본 인계서, README, 개발환경 문서 연결 | 로컬 링크·내용·결과 개수 대조 | 충족 |
| PROCESSING 중 resume·실제 /end 경합·내용 없는 종료 확인과 600초 HTTP 접근 | SCRUM-101/102/103 및 87/88 연동 대상 | 해당 API 인수 테스트는 후속 필요 | 상세 API 미구현: 후속 범위 |
| 실제 AI/요약·음성 자산·자동 worker | 후속 구현 대상 | 후속 통합 검증 필요 | 미구현: 후속 범위 |
| 413·429 전체 공통 계약 | 당시 미확정/미연결 의존성. 현재 전역 429는 §7·§12 참조 | 당시 해당 경계 검증 미완료 | 당시 미완료: 범위/정책·공통 연계 확인 필요 |
| 필수 CI·리뷰·PR 병합·development 반영·Jira Done | 팀 실행 절차 | 이번 문서 작업에서 원격 상태 확인/변경하지 않음 | 미검증 |

SCRUM-86의 구현·로컬 검증 충족과 Jira Task의 최종 Done은 구분한다.
후속 API·공통 의존성의 책임과 인수 범위를 명시하고, 최종 완료는 [팀 실행 규칙](AGENT_WORKFLOW.md#3-상태-전환)의 실제 CI·리뷰·병합·Jira 결과로 확인한다.

## 9. SCRUM-88 내부 발화 접수

[TurnAcceptanceService](../src/main/java/com/dodamdodam/backend/conversation/application/TurnAcceptanceService.java)의
`accept(AuthenticatedSession, childId, conversationId, clientRequestId, byte[] originalAudio)`를 사용한다.
로그인 문맥은 HTTP 계층이 서버에서 얻어 전달하며 클라이언트 본문으로 구성하지 않는다.
원본 바이트를 호출 중 수정하지 않는다. multipart·음성 검증·HTTP 접수와 P0 Mock 호출은 §16을 따른다.

- 해시는 업무 Tx 밖에서 원본 audio 바이트만 SHA-256 소문자 hex64로 계산한다. 파일명·MIME·boundary·요청 키·재인코딩 결과는 입력에 없다.
- 외부 업무 Tx에서의 호출은 NEVER로 거부한다. 내부 TransactionTemplate의 접수 커밋 성공 후에만 `Acceptance`를 반환한다.
- 계정→현재 문맥→소유 아이→대화→기존 요청/PROCESSING→기존 link 순으로 잠근다. 링크까지 잠근 뒤 현재 문맥·DB 시각을 재검사한다.
- ENDED→이용시간→CLOSING/당일/예정 종료→현재 연결 검사를 통과한 뒤 키·해시를 판정한다. 신규 저장 후에도 문맥·시각을 확인하며 자정 경과는 rollback한다.
- 같은 키·같은 해시는 기존 PROCESSING/SUCCEEDED/FAILED를 그대로 재사용하고 원래 기한을 연장하지 않는다. 같은 키·다른 해시는 IDEMPOTENCY_CONFLICT, 새 키·기존 PROCESSING은 TURN_IN_PROGRESS다.
- 다른 키에 같은 해시가 있어도 동일 요청으로 합치지 않는다. 처리 중 발화가 없으면 신규 발화로 접수한다.
- 대화 잠금 아래 FAILED를 포함한 모든 상태의 MAX(sequence)+1로 순번을 부여한다. 첫 발화는 1이고 저장된 순번은 재사용하지 않는다.
- 서버 UUID·잠금 후 DB created_at·created_at+명시 설정값의 원래 deadline으로 INSERT한다. PROCESSING·양쪽 OMITTED/null·error_code/completed_at NULL이며 V6의 요청/순번 UNIQUE와 PROCESSING 부분 UNIQUE를 유지한다.

[ConversationTurnRepository](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/ConversationTurnRepository.java)는
기존 요청/대상 발화 잠금 조회·PROCESSING 잠금·다음 순번·신규 INSERT·§10 조건부 결과 UPDATE를 담당하며 기존 업무 Tx가 필수다.
대화 조회·잠금과 DB clock_timestamp는 기존 ConversationRepository를 재사용한다. 저장 장애·무관한 제약 위반을 업무 충돌로 일괄 변환하지 않는다.

`app.conversation.turn.processing-timeout` / `TURN_PROCESSING_TIMEOUT`은 기본값 없이 양의 마이크로초 정밀도 Duration을 요구한다.
내부 접수 테스트의 60초는 합성 설정이다. SCRUM-87의 P0 HTTP 검증은 §16의 20초를 사용한다. 관찰된 발화의 조건부 만료와 자동 정리의 책임은 §16에서 구분한다.

### 내부 반환값과 결과 저장 문맥

| `Acceptance` 필드 | 의미 |
| --- | --- |
| turn | 기존 공개 10필드 TurnView. 요청 키·해시·기한·세션은 포함하지 않음 |
| processingDeadlineAt | DB에 저장된 원래 처리 기한. 내부 결과 저장 판정용이며 공개 응답에 그대로 직렬화하지 않음 |
| newlyAccepted | 이번 신규 접수가 커밋된 실행자만 true. 재전송은 false이며 crash/재시작 후 AI 재실행 권한이 아님 |
| completionPermit | 최초 신규 접수 커밋 후에만 존재하는 Optional AcceptedTurn. 기존 키 재사용에는 발급하지 않음 |

SCRUM-87은 최초 접수 자격을 받은 실행자만 업무 잠금 밖에서 P0 Mock AI를 한 번 시도하도록 연결한다.
접수 성공은 최종 HTTP 내용 전달 권한을 보장하지 않으므로 응답 직전 로그인·소유권·시간·상태·연결을 별도로 재검사해야 한다.

결과 저장은 §10의 AcceptedTurn으로만 연결한다. Acceptance와 AcceptedTurn은 생성자를 공개하지 않으며
외부 입력으로 account/child/conversation/turn ID를 조합해 성공/실패를 저장하는 서비스 진입점은 없다.
문맥에는 최초 접수에서 검증한 계정·원래 보안 문맥·아이·대화·발화만 묶고 원본 음성·해시·텍스트는 보관하지 않는다.
이전 접수 결과나 newlyAccepted를 현재 상태·원래 기한의 재검사 대신 신뢰해서는 안 된다.

## 10. SCRUM-88 결과 저장·ACTIVE 조건부 만료

### 결과 저장 진입점

[TurnResultService](../src/main/java/com/dodamdodam/backend/conversation/application/TurnResultService.java)의
`succeed(AcceptedTurn, AllowedText child, AllowedText reply)`와
`fail(AcceptedTurn, String errorCode, AllowedText child, AllowedText reply)`를 사용한다.
AllowedText는 기존 AllowedTextPolicy.select 결과만 전달하며 child/reply를 독립 판정한다.

| 판정 | 저장할 값 |
| --- | --- |
| VISIBLE | 저장·표시가 모두 명시적으로 허용된 원문 |
| REDACTED | 저장·표시가 모두 명시적으로 허용된 AI 가공문. 서버가 임의로 가공문을 만들지 않음 |
| OMITTED·visibility/허용 신호 누락·저장/표시 중 하나라도 불허/미확정·허용문 누락 | 해당 필드 null·OMITTED. 반대편 허용문은 보존 |

null AllowedText도 OMITTED로 취급한다. 원래 금지 문자열을 결과 DTO·예외·로그·DB에 옮기지 않는다.
실제 AI wire·허용 신호는 D13/D14 대기이며 테스트는 합성된 명시적 허용 입력이다.

- 문맥은 최초 신규 접수에서 `completionPermit().orElseThrow()`로 받아 해당 실행자의 후속 저장에 전달한다. HTTP 입력·응답·영속 작업 token으로 사용하지 않는다.
- 계정→원래 문맥(존재하면)→소유 아이→대화→대상 발화를 잠근 뒤 clock_timestamp를 읽는다. 원래 문맥의 만료·폐기·버전 불일치 자체는 기접수 결과 저장을 차단하지 않는다.
- 발화 상태는 PROCESSING/SUCCEEDED/FAILED만 사용한다. 대상 PROCESSING·completed_at NULL·DB 판정 시각<저장된 processing_deadline_at일 때만 조건부 UPDATE하고 completed_at에 그 DB 시각을 저장한다. 성공 오류는 NULL이며 실패는 STT_NO_SPEECH/AI_UPSTREAM_FAILED만 받는다. FAILED도 양쪽 허용문을 개별 보존한다.
- 전체 기한 equality부터는 AI_TIMEOUT/FAILED 조건부 만료를 우선한다. 늦은 결과의 텍스트는 저장하지 않으며 기존 terminal은 변경하지 않는다. 원래 deadline·created_at·sequence는 수정하지 않는다.
- 결과 저장 뒤 같은 Tx에서 공통 조정기의 OBSERVE를 호출한다. 상위 잠금을 이미 보유하므로 발화 잠금 후 새 상위 잠금을 역순으로 잡지 않는다. CLOSING의 마지막 terminal은 ENDED와 PENDING/EMPTY·적격 links 기한까지 함께 커밋/rollback한다.

두 진입점은 외부 업무 Tx를 NEVER로 거부하고 내부 TransactionTemplate 커밋 후 Settlement를 반환한다.
Settlement는 turnId/status/changed/ClosureResult 메타데이터만 담으며 TurnView·텍스트·아이 전달 권한을 포함하지 않는다.
종료 확인 응답으로 ClosureState 전체를 직렬화하지 않는다. endedNow=true는 이 서비스 커밋 이후 후속 요약 시도 연결에 사용할 수 있으나 AI 실행을 보장하지 않는다.
실제 요약 실행은 SCRUM-107이며 start·응답 재검사·결과/만료 정리 등 모든 종료 경유점에 연결해야 한다.

### ACTIVE 일반 timeout과 저장·전달 경계

`expireOverdue(accountId, childId, conversationId)`는 운영 worker가 DB에서 선정한 신뢰된 후보를 처리할 내부 진입점이다.
소유 아이·대화 조합과 상위 잠금 순서를 확인한 뒤 PROCESSING을 잠그고 DB 시각을 새로 읽어
기존 ConversationClosureRepository.expireProcessing을 실행한다. 반환 expired는 해당 조건부 UPDATE의 영향 행 수다.
ACTIVE의 일반 만료를 위해 REQUEST_END를 호출하지 않으며 예정 자정 전에는 ACTIVE/NOT_STARTED를 유지한다.
예정 자정 이후나 기존 CLOSING은 뒤따르는 OBSERVE가 기존 종료 계약대로 정리한다.
후보 스캔·주기 실행·재시작 catch-up·요약 만료·외부 AI 재호출은 구현하지 않았다. 실행자는 SCRUM-110 범위다.

저장과 아이 내용 전달은 별개다. 기접수 허용 결과는 세션 무효화·CLOSING·자정 이후에도 원래 deadline 내 저장할 수 있다.
아이용 POST/GET은 현재 로그인·소유권·당일 ACTIVE·서비스 시간·현재 연결을 응답 직전 다시 검사해야 한다.
이번 테스트는 현재 접근 검사가 있는 접수 재사용 경로로 무효 세션/종료의 내용 접근 차단을 확인하며 신규 HTTP API를 만들지 않는다.
SUCCEEDED/FAILED의 허용 텍스트만 요약 입력이 되고, 양쪽 모두 없으면 기존 EMPTY를 유지한다. FE 고정 첫 인사는 저장하지 않는다.

### 검증과 추가 시나리오

[TurnResultTests](../src/test/java/com/dodamdodam/backend/conversation/application/TurnResultTests.java)는 실제 PostgreSQL에서
terminal/기한의 SQL 조건·원래 기한 불변·독립 visibility·무효 세션의 저장/전달 분리·결과/timeout/end 경합·종료 실패 rollback을 검증한다.
업무 시각은 기존 DB 시각 조회의 반환값을 고정/이동하며 실제 row lock 대기는 pg_blocking_pids로 확인한다.
실제 운영 AI·브라우저·여러 서버·주기 worker 인수를 수행했다고 확대하지 않는다.

결과/end/만료 3자 경합·다중 기존 세션 복구기한·원래 문맥 정리 후 저장·새 대화와 이전 callback 분리는 §11에서 검증한다.
실제 프로세스 재시작·catch-up/sweep·요약 AI 실행자는 후속 Jira 범위를 유지한다.

## 11. PostgreSQL 통합·동시성 검증 근거

이 절은 SCRUM-88 당시 검증 기록이다. SCRUM-85의 최신 전체 검증은 §12를 따른다.

기준은 P0 v3.1과 [SCRUM-88](https://dodamdodam.atlassian.net/browse/SCRUM-88)의 저장·허용 텍스트 수용 조건이다.
JDK 25·Gradle Wrapper·`postgres:18.6-alpine`은 현재 브랜치 설정을 따르며 기존 TestcontainersConfiguration을 사용한다.
별도 DB 인프라·운영 Controller·migration을 추가하지 않는다. 모든 데이터는 합성 계정·텍스트·바이트 배열이다.

| 검증 범위 | 실제 테스트 근거 |
| --- | --- |
| FK·요청/순번 UNIQUE·PROCESSING 부분 UNIQUE·hex64·sequence≥1 | [ConversationSchemaTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/ConversationSchemaTests.java)의 실제 PostgreSQL 허용/거부 사례 |
| 상태별 NULL·visibility·완료/처리기한 CHECK·V5 업그레이드·Flyway 재실행 | ConversationSchemaTests의 상태/시간/이관 경계 검사 |
| 독립 Tx의 인덱스 충돌 대기·실패와 rollback | [TurnAcceptanceTests](../src/test/java/com/dodamdodam/backend/conversation/application/TurnAcceptanceTests.java)의 databaseUniqueWaitsForOtherTransactionAndRejectsOnlyConflictingInsert. 충돌 원인별 SQLSTATE 23505와 실제 제약 이름 확인 |
| 첫/후속/FAILED 이후 sequence·같은 키/해시 재사용·다른 해시/PROCESSING 충돌·신규 커밋 실행자 | TurnAcceptanceTests의 접수·멱등성·순번·두 동시 요청·저장/커밋 실패 검사 |
| 조건부 SUCCEEDED/FAILED·terminal 불변·원래 deadline·equality부터 ACTIVE/CLOSING 만료 | [TurnResultTests](../src/test/java/com/dodamdodam/backend/conversation/application/TurnResultTests.java)의 상태/기한 SQL 검사 및 결과/timeout 경합 |
| completed_at의 실제 DB 판정 시각 | TurnResultTests의 timeoutStoresTheExactUnmockedPostgresqlDecisionTime. 실제 clock_timestamp 반환값과 저장 시각을 비교하며 만료 fixture 날짜도 DB 현재일에서 계산 |
| 접수 선행/종료 선행·MANUAL/MIDNIGHT 불변·종료 후 신규 접수 차단 | TurnAcceptanceTests, TurnResultTests 및 [ConversationClosureCoordinatorTests](../src/test/java/com/dodamdodam/backend/conversation/application/ConversationClosureCoordinatorTests.java)의 실제 서비스 경합 |
| 결과/end/timeout의 선행 실행자 각각·상위 잠금 순서·최초 ENDED 1회·다중 600초 복구 | TurnResultTests의 threeWayRaceFollowsParentLocksAndIssuesOneEndWithFixedRecovery. 기한 직전/equality 각각 세 실행자를 선행시킨 독립 Tx 검사 |
| 빈 대화/전부 OMITTED의 EMPTY·허용 FAILED의 PENDING·같은 날 새 시작 | ConversationClosureCoordinatorTests와 TurnResultTests의 요약 입력/새 대화 검사 |
| 이전 callback/timeout이 새 대화의 PROCESSING·sequence·deadline을 변경하지 않음 | TurnResultTests의 oldCallbackCannotModifyNewConversationStartedWhileOldSummaryIsPending |
| 세션 만료·폐기·버전 변경·원래 문맥 정리 후 저장과 현재 내용 접근 차단 | TurnAcceptanceTests와 TurnResultTests의 서버 문맥/소유권/연결 검사. 새 로그인에 연결을 자동 생성하지 않음 |
| 금지 원문의 DB·로그·예외·진단 문자열 미보관·독립 visibility·REDACTED 허용문 | [AllowedTextPolicyTests](../src/test/java/com/dodamdodam/backend/conversation/application/AllowedTextPolicyTests.java), TurnResultTests의 허용 입력/출력 캡처 검사 |
| 공개 필드·NULL·KST 초 정밀도·순차 성공/실패 샘플 | [ConversationViewSerializationTests](../src/test/java/com/dodamdodam/backend/conversation/dto/ConversationViewSerializationTests.java) 및 실제 저장 결과의 TurnView 직렬화 검사 |

3자 경합은 첫 계정 잠금 보유자를 정하고 나머지 두 Tx의 PostgreSQL 대기를 확인한 뒤 진행한다.
다중 대기자의 tuple 잠금 큐를 고려해 pg_blocking_pids의 직접/간접 경로가 최초 보유자에 도달하는지 확인하며,
pg_stat_activity의 계정 FOR UPDATE·Lock 대기와 하위 행 NOWAIT 검사도 함께 사용한다. Thread.sleep으로 경합 성공을 추정하지 않는다.

관련 테스트 명령은 다음과 같다. 반복 검증은 전체 DB 구성을 바꾸지 않고 새 경합 메서드만 다시 실행한다.

```powershell
.\gradlew.bat test --tests 'com.dodamdodam.backend.conversation.*' --no-daemon --no-build-cache --console=plain
.\gradlew.bat test --tests '*TurnAcceptanceTests.databaseUniqueWaitsForOtherTransactionAndRejectsOnlyConflictingInsert' --tests '*TurnResultTests.threeWayRaceFollowsParentLocksAndIssuesOneEndWithFixedRecovery' --rerun-tasks --no-daemon --no-build-cache --console=plain
.\gradlew.bat clean check --no-daemon --no-build-cache --console=plain
```

HEAD `4685109` 기준 2026-11-17 KST 검증 결과는 다음과 같다. 각 실행은 서로 겹치는 범위이므로 건수를 합산하지 않는다.

| 실행 범위 | 결과 |
| --- | --- |
| 대화 전체, 빌드 캐시 비활성 | 15 suites / 670 tests, 실패·오류·건너뜀 0 |
| UNIQUE 대기 3건 + 3자 경합 6건 강제 재실행 | 2 suites / 9 tests, 실패·오류·건너뜀 0 |
| 직전 완료 여부 점검의 전체 clean check, 빌드 캐시 비활성 | 42 suites / 1,201 tests, 실패·오류·건너뜀 0; 대화 15 suites / 670 tests 포함 |

당시 XML의 주요 suite는 Schema 181·Acceptance 52·Result 83·AllowedTextPolicy 87·ViewSerialization 11·ClosureCoordinator 27개다.
2026-11-17 인계서 확인에서는 같은 HEAD의 XML 결과를 재집계하고 문서 링크·코드/명세 대응·diff 공백을 확인했다. 그 문서 확인 때는 전체 테스트를 새로 실행하지 않았다. SCRUM-85의 이번 재실행 결과는 §12에 구분한다.

앞선 PostgreSQL 시험 보강에서는 16개 사례를 추가했으며 당시 운영 코드·V1~V6·Testcontainers 구성은 변경하지 않았다.
다중 대기자가 최초 보유자를 직접 차단자로 표시한다는 테스트 가정은 실제 PostgreSQL 대기 경로 확인으로 수정했다.
환경 장애나 운영 코드 오류를 수정한 결과로 보고하지 않는다.

직전 완료 여부 점검의 기존 P0 검증기는 PASS였다. OpenAPI 24 paths/26 operations/61 schemas·도식 32개·P0 링크 458개를 검증했고,
실제 DTO 11/10필드·Enum 5종·V6/ERD/사전의 공통 3개 테이블 및 순차 샘플을 대조했다.
과거 원본 9개가 없어 원본 해시와 과거 원본/v2 스키마 직접 비교는 수행하지 않았다. 현재 게시 산출물의 정합성을 검증한 결과다.

공개 샘플은 [성공](../src/test/resources/com/dodamdodam/backend/conversation/dto/turn-succeeded.json)과
[실패](../src/test/resources/com/dodamdodam/backend/conversation/dto/turn-failed.json)다.
각각 sequence 1의 14:09:00~02, sequence 2의 14:09:20~24(KST)로 처리 시간이 겹치지 않는다.
SCRUM-88 당시 실제 검색 API/인덱스·요약 AI 소비는 미구현이었다. 당시 DB·로그·오류·공개 DTO의 금지 원문 배제 및 허용 요약 입력 판정을 검증했다.
현재 보호자 기록 조회·허용문 검색은 SCRUM-108에서 구현·검증했으며 §14를 따른다. 실제 요약 AI 소비는 SCRUM-107, FE 기록·검색 화면 연동은 SCRUM-149·150·151의 인수 범위다.

합성 문맥 정리는 실제 서버 재시작 시험이 아니며 실제 AI wire·음성 파일·브라우저·운영 worker 실행을 검증했다고 확대하지 않는다.
v2 운영 DB 이관도 수행하지 않는다. 이 저장소는 V4부터 nickname 필수이고 V6가 대화 테이블을 처음 생성하며,
실제 v2 대상 DB가 지정되지 않았으므로 검증 범위는 기존 migration 재현·V5→V6 보존까지다.
[ERD 이관 전제](p0/Integrated_ERD_Design.md#102-v20--v31-데이터-이관-초안)는 기존 name을 nickname으로 backfill하기 전 길이/trim 검증,
기존 ENDED의 MIDNIGHT/기존 scheduled_end_at 경계 검증이며 유효하지 않은 기존 시각은 임의 보정하지 않고 중단·분류한다.
이 전제를 검토한 것이 실제 v2 이관을 실행·검증했다는 의미는 아니다.

## 12. SCRUM-85 아이 Home 구현과 최종 검증

### 공개 계약과 요청 처리

[SCRUM-85](https://dodamdodam.atlassian.net/browse/SCRUM-85)의 설명·완료 조건과
[API §7.2](p0/api/06-conversations.md#section-7-2), [ChildHome 스키마](p0/api/schemas/conversations.md#section-14-33)를
2026-11-20 KST에 대조했다. 아래는 해당 Backend 구현 범위이며 후속 API·FE·AI 인수 완료를 의미하지 않는다.

`GET /api/v1/children/{childId}/home`은 기존 Security → `AuthenticatedSessionService` 인증 →
`StartConversationRequest.parseChildId` UUID 검사 → `ChildService.requireChildAccess` 소유권 →
`ChildHomeService.getHome` 순서로 처리한다. GET에 CSRF 검사나 보호자 PIN 검사를 추가하지 않는다.
성공은 `data` envelope 안에 다음 7필드만 반환한다.

| 필드 | 구현 계약 |
| --- | --- |
| child | childId/name/nickname/characterId. 기존 ChildContext에서 최소 프로필만 매핑하며 name과 nickname을 구분 |
| greeting | `{nickname}, 오늘도 반가워!` 서버 고정 문구 |
| joinedAt | ChildContext.createdAt, 즉 실제 아이 등록 시각을 KST +09:00·초 정밀도로 공개 |
| daysTogether | KST 현재 날짜와 등록 날짜의 차이 + 1, 등록 당일 1 |
| activeConversationId | 이용시간 안의 당일 ACTIVE이며 현재 session_security 문맥의 기존 link가 있을 때만 ID, 나머지는 명시적 null |
| menus | TALK/PLAY 각 1개·해당 순서. TALK은 canEnter에 따라 AVAILABLE/UNAVAILABLE, PLAY는 COMING_SOON |
| availability | timeZone/serverTime/serviceDate/opensAt/closesAt/canEnter/reason/nextOpensAt의 8필드 |

`timeZone=Asia/Seoul`, serviceDate는 KST 현재일, opensAt은 당일08시, closesAt은 다음 날00시다.
공개 시각은 모두 KST +09:00·초 정밀도이며 serviceDate는 날짜다. nullable 필드는 생략하지 않는다.

| 최종 판정 | canEnter / reason | activeConversationId / nextOpensAt |
| --- | --- | --- |
| KST 00:00 이상 08:00 미만 | false / OUTSIDE_SERVICE_HOURS. CLOSING보다 우선 | null / 당일08시 |
| KST 08:00 이상 다음 날00:00 미만, 정리 후에도 CLOSING | false / CONVERSATION_CLOSING | null / null |
| 같은 이용시간, CLOSING 없음 | true / null | 현재 연결의 당일 ACTIVE ID 또는 null / null |

로그인·소유권이 유효하면 시간 외와 CLOSING도 200이다. 잘못된 UUID는 400 VALIDATION_FAILED,
인증 무효는 401 AUTHENTICATION_REQUIRED, 미존재/미소유 아이는 404 RESOURCE_NOT_FOUND다.
기존 전역 429 RATE_LIMITED·Retry-After, 인증 저장소 장애 503 AUTH_STATE_UNAVAILABLE,
업무 DB 장애 500 INTERNAL_ERROR와 `error.code/message/requestId/fields`를 재사용한다.
모든 응답의 서버 `X-Request-ID`·`Cache-Control: no-store`·명시적 credentialed CORS 정책을 유지한다.

### 재사용·잠금·조건부 정리

`getHome`은 기존 쓰기 가능 `@Transactional` 업무 Tx다. 기본 projection은 읽기지만 조건부 정리가
같은 Tx에서 일어날 수 있으므로 `readOnly=true`를 사용하지 않는다.

1. `SessionSecurityRepository.requireCurrentContextForUpdate`로 계정·현재 보안 문맥을 잠그고,
   `ChildService.requireChildAccessForUpdate` 후 `getChildContext`로 기존 아이 문맥을 조회한다.
2. `ConversationRepository.findUnendedForUpdate`로 해당 아이의 ACTIVE/CLOSING만 잠근다.
   상위 잠금 순서는 계정 → 보안 문맥 → 아이 → 대화 → 발화 → 연결이다.
3. CLOSING 또는 예정 자정에 도달한 ACTIVE는 기존 `ConversationClosureCoordinator.reconcile(..., OBSERVE)`에 맡긴다.
   이 경로의 PROCESSING 만료를 중복 실행하지 않는다. 아직 자정 전 ACTIVE는 기존
   `ConversationClosureRepository.lockProcessingTurns/expireProcessing`만 재사용한다.
4. 일반 Home 경로는 잠금 대기 뒤 문맥과 저장 세션을 재검증하고,
   `AuthenticatedSessionService.requireCurrentStoredSessionCheckedAt()`이 반환한 DB 시각을 업무 판정에 사용한다.
   대화 종료 조정기 경로는 조정기 내부의 `ConversationRepository.currentTime()`으로 DB 시각을 읽으며,
   Home은 조정기가 반환한 `ClosureResult.checkedAt()`을 업무 판정 시각으로 보존한다.
   기존 기한 equality부터만 조건부 AI_TIMEOUT/FAILED로 정리하며, 기한이 남은 PROCESSING은 유지한다.
   ACTIVE의 일반 발화 만료만으로 수동 종료를 요청하지 않는다.
5. `ConversationServiceHours.isOpen`, serviceDate·scheduledEndAt·현재 상태를 확인한 후 필요한 경우에만
   `hasLinkForUpdate`로 현재 문맥의 기존 연결을 확인한다. 발화·현재 연결 잠금 뒤 업무 판정 시각이
   자정에 도달했으면 같은 조정기로 정리한 결과를 DTO에 반영한다.

마지막 `requireCurrentSession()` 인증 검사는 생략하지 않는다. 다만 그 반환 시각으로 정리와 함께
확정한 업무 판정 시각을 덮어쓰지 않으며, 같은 업무 판정 시각으로 ACTIVE 접근 조건과 Home 응답을 구성한다.
최초 조회와 응답 직전 재조회 각각에서 이 구분을 유지한다.

이전 날짜 ACTIVE의 최초 경계는 예정 자정/MIDNIGHT이며 기존 MANUAL CLOSING의 경계·원인은 보존한다.
기한 내 작업이 남으면 CLOSING을 유지한다. 모두 terminal일 때 조정기가 실제 endedAt으로 ENDED를
확정하고 허용 입력 유무에 따라 기존 PENDING/EMPTY 및 적격 기존 연결의 endedAt+600초를 원자 기록한다.
이것은 기존 정리 규칙의 재사용이며 Home이 종료 완료나 요약 성공을 추정하는 것이 아니다.
ENDED 기록과 이전 요약 PENDING은 같은 날 새 키의 대화 시작을 막지 않는다.

Home은 대화·발화·새 link·AI/TTS/요약 실행을 생성하지 않는다. 기존 deadline·terminal 결과·최초 종료 경계·
bound_at을 바꾸거나 반복 조회로 종료 복구기한을 늘리지 않는다. 시간 외·미연결·새 로그인이어도 같은 규칙이다.
SPRING_SESSION 프레임워크 저장과 auth_rate_limits의 별도 예산 예약은 계속 수행되므로 요청 전체가
DB 무쓰기라는 뜻은 아니다. 테이블·migration·새 SQL·인증/대화 규칙은 SCRUM-85에서 추가하지 않았다.

### 응답 직전 재검사

`ChildHomeController`는 최초 조회 성공 후 검증된 문맥·childId를 request 표식으로 남긴다.
`ChildHomeResponseFilter`는 Security order+2에 한 번 등록하고 정확한 Home 경로의 GET·HEAD 응답을 캐싱한다.
성공 표식이 있는 200에서 요청 세션의 인증을 최초 문맥과 대조하고, 쿠키 갱신 후 JDBC 저장 세션을 확인한 뒤
최초 조회와 별도 Tx로 `getHome`을 호출해 자녀 접근 권한과 최신 홈 상태를 재검사한다.
GET은 최신 JSON과 `Content-Length`를 전달하며, HEAD의 성공·오류 응답은 본문 0바이트로 전송한다.
HEAD의 `Content-Length`는 응답 표현의 바이트 길이를 나타낸다. 자녀 삭제는 기존 404로 처리한다.
인증 무효·확인 장애는 이전 성공 본문·길이·갱신 쿠키를 제거한 뒤 공통 처리기의 401·503으로 처리한다.
등록 순서·공통 헤더·캐시와 writer/flush 처리의 상세는
[개발환경 §10.6](DEVELOPMENT_SETUP.md#106-필터-실행-순서와-변경-기준)을 따른다.

#### SCRUM-202 회귀 검증

커밋 `3000705`에서 Home HEAD를 재검사 대상으로 추가했다. 후속 검증은 같은 `ResponseGate`로 최초 조회가
커밋된 뒤 변경 순서를 제어했다. 실제 HTTP에서 정상 HEAD 200, 자녀 삭제 후 HEAD 404, JDBC 세션 삭제 후
HEAD 401의 본문이 모두 0바이트였다. 같은 자녀 삭제 경합의 GET은 기존 `RESOURCE_NOT_FOUND` JSON을 반환했다.
필터 단위 테스트는 HEAD 500 전환에서 오류 표현의 길이와 공통 헤더·다른 쿠키가 남고, 이전 성공 본문·`Location`·
세션 갱신 쿠키가 제거되는 것을 확인했다.

`./gradlew test --tests "com.dodamdodam.backend.home.*"`는 기존 GET 최신 JSON·세션 무효화·상태 및 시간 경계와
필터 등록 순서·경로 격리를 포함해 308개를 통과했다. PostgreSQL Testcontainers를 사용한
`./gradlew clean check --offline --no-daemon`은 2,259개를 통과했다. 두 실행 모두 실패·건너뜀은 0개였다.

### FE 연동과 후속 Task 경계

- Home은 기존 로그인 쿠키를 `credentials: 'include'`로 보낸다. 시간 계산은 응답의 serverTime/timeZone/
  serviceDate를 기준으로 하며 화면 복귀 시 다시 조회한다. 응답은 이후 시점의 진입 권한을 보장하지 않는다.
- 아이 화면 호칭은 nickname, 캐릭터 표시는 characterId를 사용한다. 서버 Home greeting과 별개인
  대화 화면의 FE 고정 첫 인사는 AI/TTS·발화 저장·발화 수·요약에 보내지 않는다. 실제 FE 동작 인수는 별도다.
- `canEnter=false`에서는 TALK을 진입 불가로 표시한다. 시간 외에는 CLOSING/ENDED를 구분하거나 종료
  완료를 추정하지 않고 opensAt/nextOpensAt부터 Home을 재확인한다. closingConversationId는 제공하지 않는다.
- `activeConversationId=null`만으로 DB에 ACTIVE가 없다고 판단하지 않는다. 새 로그인에 기존 link를
  만들지 않으므로 미연결 ACTIVE도 null이다. 기존 시작 API의 ACTIVE 충돌 등 응답을 처리하고,
  명시 resume·현재 문맥 연결·전체 허용 turns 복원은 **SCRUM-101**에 맡긴다.
- 화면 이탈은 대화를 종료하지 않는다. 이야기 마치기의 0바이트 POST /end·CSRF·202→200 처리는
  **SCRUM-102**, 적격 기존 연결의 내용 없는 receipt·600초 접근 판정·응답 유실 복구는 **SCRUM-103**이다.
  Home은 receipt나 종료 복구 권한을 반환하지 않는다.
- Home의 요청 시 조건부 정리는 전역 후보 탐색·주기 실행·재시작 catch-up/sweep을 대신하지 않는다.
  이는 **SCRUM-110**이며, 실제 요약 실행·기한 처리는 **SCRUM-107**, 음성/AI 연결은 **SCRUM-87/89**다.
  학습·사진·게임·보상·감정 분석을 이번 P0 범위에 추가하지 않는다. 전체 책임표는 §6을 유지한다.

### 최종 검증 기록

코드 HEAD `1fb0129`와 이번 문서 변경 작업 트리에서 2026-11-20 KST에 아래 명령을 재실행했다.
각 범위는 중복되므로 서로 또는 이전 §8·§11의 과거 건수와 합산하지 않는다.

| 명령 | 이번 최종 실행 결과 |
| --- | --- |
| `.\gradlew.bat compileJava` | 성공, UP-TO-DATE |
| `.\gradlew.bat test --tests "com.dodamdodam.backend.home.*"` | 5 suites / 171 tests, 실패·오류·건너뜀 0 |
| `.\gradlew.bat clean check` | 70 suites / 1,767 tests, 실패·오류·건너뜀 0 |
| `python docs/p0/support/validate_contract.py` | 기본 Python은 의존성 누락으로 실패. 별도 임시 venv의 Python에 `-X utf8`을 적용한 재실행은 PASS |
| `git diff --check` | 성공 |

Home 세부 건수는 Serialization 23·Service 24·Controller 21·ResponseFilter 47·Contract 56개다.
최종 전체 테스트는 Docker/PostgreSQL Testcontainers를 사용하며 환경 제약을 성공이나 skip으로 대체하지 않는다.

P0 검증 전용 임시 venv에는 [P0 검증 안내](p0/README.md#검증-재실행)의 Python 패키지만 설치했다.
시스템 Python·프로젝트 의존성·검증 스크립트는 변경하지 않았다. 기본 Python 3.11에서는
`openapi_spec_validator`가 없어 시작하지 못했으며, 패키지 설치 후에도 Windows 기본 CP949로
UTF-8 OpenAPI를 읽으면 UnicodeDecodeError가 발생했다. 임시 venv의 Python으로
`python -X utf8 docs/p0/support/validate_contract.py`와 같은 방식으로 실행해 해결했다.
검증 결과는 24 paths / 26 operations / 61 schemas, P0 로컬 링크 460개·도식 32개 PASS다.
이 결과는 SVG 재렌더나 실제 서버/AI 실행을 포함하지 않는다. 과거 원본 9개 부재로 원본 해시 확인과
원본/v2 스키마 직접 비교는 미실행이다. 별도로 수정 문서 2개의 로컬 파일 링크 94개에서 누락이 없음을 확인했다.

Home 검증은 다음 기존 5개 suite를 사용한다. HTTP 통합은 기존 TestcontainersConfiguration의 PostgreSQL,
실제 Spring Session JDBC와 임의 포트 서버를 사용한다. 경계 테스트의 `now(at)`는 일반 Home 경로의
`requireCurrentStoredSessionCheckedAt()` 반환값에 사용하는 `homeClock`과, 대화 종료 조정기 경로의
`ConversationRepository.currentTime()` spy 반환값을 같은 `at`으로 함께 설정한다.
인증 spy는 `invocation.callRealMethod()`로 실제 인증 검사와 SQL을 먼저 실행한 뒤 `homeClock`의 시각을 반환한다.
저장소 시각은 spy의 반환값만 제어하며, 업무 SQL·트랜잭션·상태 전이는 실제 실행한다. DB 서버 시계 자체를 바꾸지 않는다.
저장소 시각만 고정하면 자정 경계에서 두 경로가 서로 다른 KST 날짜를 볼 수 있으므로 두 반환 시각을 함께 제어한다.
마지막 인증 검사는 유지하되 그 반환 시각으로 이미 확정된 업무 판정 시각을 덮어쓰지 않는지도 검증한다.
ResponseGate/latch와 pg_blocking_pids로 응답·잠금 대기 순서를 확인하며 sleep으로 추정하지 않는다.

| suite | 검증 대상 |
| --- | --- |
| [ChildHomeSerializationTests](../src/test/java/com/dodamdodam/backend/home/dto/ChildHomeSerializationTests.java) | 7/4/8필드·nickname·등록일 포함·자정/월말/연말/윤일·이용시간·명시 null·KST 초 정밀도 |
| [ChildHomeServiceTests](../src/test/java/com/dodamdodam/backend/home/application/ChildHomeServiceTests.java) | 접근/잠금 순서·기존 종료 조정 재사용·당일 상태/연결·정리 후 재검사·생성 호출 없음 |
| [ChildHomeControllerTests](../src/test/java/com/dodamdodam/backend/home/api/ChildHomeControllerTests.java) | 기본 HTTP·envelope·공통 오류/헤더·필터 등록/순서 |
| [ChildHomeResponseFilterTests](../src/test/java/com/dodamdodam/backend/home/api/ChildHomeResponseFilterTests.java) | 자정·상태/연결/인증 변경·성공 본문 제거·writer/output stream/flushBuffer·길이/헤더·경로 격리 |
| [ChildHomeContractTests](../src/test/java/com/dodamdodam/backend/home/api/ChildHomeContractTests.java) | 실제 DB/세션/HTTP·반복 진입·기존/새 로그인·당일 ENDED 후 새 시작·이전 날짜 정리·기한 ±1µs/equality·terminal/경계/bound_at/복구기한 보존·응답/계정 잠금/동시 조회 경합·실제 장애 503/500·정리 rollback·전역 429·새 업무 행 미생성 |

### 완료 조건 대응과 미검증 범위

아래 10개 항목은 현재 게시 계약에 대한 Backend 구현·로컬 검증 범위에서 충족을 확인했다.
Jira 상태·Story Point·PR/CI/리뷰/병합 완료 및 아래 별도 미검증 범위와는 구분한다.

| 완료 조건 | 구현·검증 근거 |
| --- | --- |
| DTO 및 날짜 계산 | ChildHome.from·SerializationTests 및 ContractTests의 DB 등록 시각/달력 경계 |
| 기존 인증과 소유권 | 공통 인증/ChildService 재사용·Controller/ServiceTests·ContractTests의 폐기/만료/버전/미소유 차단 |
| API 정상·오류 응답 | ControllerTests·ContractTests의 200/400/401/404/429/500/503·data/error·공통 헤더 |
| ACTIVE/CLOSING/ENDED 상태 | ServiceTests·ContractTests의 접근 가능한 ACTIVE·CLOSING·ENDED 및 같은 날 새 시작 |
| 시간 경계 및 이용 가능 상태 | 07:59:59/08:00/23:59:59/00:00·시간 외+CLOSING 우선순위·메뉴 |
| 현재 세션 연결 확인 | hasLinkForUpdate·연결/미연결·새 로그인·반복 Home 시 bound_at/행 수 보존 |
| 응답 직전 재검사 | ResponseFilterTests·실제 HTTP ResponseGate 경합과 DB 잠금 대기 후 최신 판정 |
| 데이터 생성 및 정리 불변성 | 업무 행 snapshot·기존 조정기·기한/최초 경계/terminal/복구기한·장애 rollback |
| 통합·회귀 테스트 | 이번 최종 검증 표의 Home 전체 및 clean check 결과 |
| 문서 일치 여부 | 개발환경 §10.6·본 §12를 실제 코드 및 Jira/API/ERD v3.1과 대조·P0 검증기·문서 링크/diff 검사 |

실제 FE 브라우저의 신규 가입→Home→resume/end 연동, 실제 공급자 로그인·운영 HTTPS/쿠키/CORS·다중 서버,
AI wire/STT/LLM/TTS/요약 호출·음성 파일 삭제·프로세스 재시작/주기 worker는 이번에 검증하지 않았다.
새 업무 행 미생성·기존 요약 상태 보존과 코드의 호출 경로를 확인한 것이 실제 외부 작업의 실행 인수는 아니다.
D13/D14의 실제 AI·음성 수치와 D17의 운영값은 기존 미확정 상태다.
P0 검증기의 과거 원문 해시·v2 직접 비교는 원본 부재로 미실행이며 현재 게시 산출물 검증과 구분한다.
로컬 검증 완료만으로 후속 Task나 원격 CI·팀원 승인·PR 병합까지 완료했다고 판단하지 않는다.

## 13. SCRUM-101 당일 ACTIVE 대화 이어하기

### 요청과 응답

`POST /api/v1/children/{childId}/conversations/{conversationId}/resume`에는 유효한 로그인과 CSRF 쿠키·헤더를 보낸다.
본문은 0바이트다. Content-Type, PIN, 시작 키는 필요 없다. 길이 미상 요청도 실제 입력이 있으면 400 `VALIDATION_FAILED`가 된다.

서버는 아이 소유권과 대화 소속, KST 08시 이상 자정 미만, 당일 ACTIVE 상태를 확인한다.
성공하면 200 응답의 `data`에 `conversationId`, `status`, `startedAt`, `turns`, `processingTurnId`, `serviceDate`, `scheduledEndAt`을 반환한다.
`turns`는 공개 가능한 전체 발화를 sequence 오름차순으로 담는다. 처리 중 발화가 없으면 `processingTurnId`는 null이다.
조회 뒤 결과 저장이 끝나더라도 이미 만든 응답의 목록과 처리 중 ID는 같은 조회 시점에 일치한다.

재개 커밋과 쿠키 갱신 후 별도 트랜잭션에서 로그인·저장 세션·소유권·시간·상태·연결을 다시 확인할 때까지 성공 본문을 보류한다.
갱신 중 다른 세션이 대화를 종료하거나 자정이 지나면 이전 ACTIVE 본문과 갱신 쿠키를 버린다.
이때 연결이 사라지면 재생성하지 않고 403 `CHILD_SESSION_REQUIRED`를 반환한다.
타인 또는 소속 불일치는 404, 이용 시간 밖은 403, 이용 시간 중 CLOSING과 ENDED는 409다.
재개로 이미 종료된 대화의 복구 기한을 얻을 수 없다. 수동 종료 HTTP는 SCRUM-102, 종료 확인·복구는 SCRUM-103의 범위다.

### 백엔드 검증

```bash
./gradlew test --no-daemon --rerun-tasks --tests '*ConversationResume*Tests' \
  --tests '*ConversationCreationContractTests' --tests '*ConversationClosureCoordinatorTests'
./gradlew clean check --no-daemon --rerun-tasks
```

PostgreSQL과 합성 데이터로 위 첫 명령의 176건을 확인했다. 이어하기 API 40건, 서비스 19건, 응답 필터 12건,
저장소 2건, 기존 생성 70건, 종료 조정 33건이 통과했다. 시간 경계는 저장소의 시각 반환값을 고정하고 실제 DB 잠금을 사용했다.

- 동일 로그인 두 요청과 서로 다른 로그인 요청을 동시에 보내 최초 연결 시각과 문맥별 한 행을 확인했다.
- 101개 발화를 복원하면서 마지막 발화가 성공·실패로 바뀌는 경우를 확인했다. 이전 응답과 재조회 모두 순서와 처리 중 ID가 일치했다.
- 종료 조정기가 선점한 잠금에서 대기하다 CLOSING·ENDED 또는 자정을 만난 요청은 연결을 추가하지 않았다.
  같은 날 새 키로 다시 시작했을 때는 새 ID와 빈 목록을 받았다.
- 실제 HTTP에서 60 KiB 합성 발화의 정상 전달을 확인했다. 응답 지연 중 문맥 폐기, 저장 세션 삭제, 아이 소유권 변경,
  연결 삭제, 종료, 자정, 저장소 장애를 각각 적용했을 때 성공 본문과 갱신 쿠키 없이 오류 JSON 하나만 전달됐다.

### [FE SCRUM-137](https://dodamdodam.atlassian.net/browse/SCRUM-137) 연동 시 확인할 항목

다음 화면 동작은 실제 브라우저에서 아직 검증하지 않았다.

1. 시작 응답이 유실되면 같은 키로 재전송한다. 미연결 로그인에서 403을 받으면 알고 있는 ID 또는 새 시작 키의
   409 `ACTIVE_CONVERSATION_EXISTS`에 담긴 `error.activeConversationId`로 이어하기를 요청한다. 403에는 ID가 없다.
2. 일반 화면 이탈 시 종료를 요청하지 않는다. 새로고침·재로그인 후 이어하기 결과로 전체 목록을 교체한다.
   처리 중 ID가 있으면 해당 발화를 추적하고 같은 음성을 다시 올리지 않는다.
3. 새 대화 화면에 이전 대화의 응답이 늦게 도착하면 응답의 `conversationId`와 현재 선택 ID를 비교해 다르면 무시한다.
   로그아웃·인증 만료 시에는 기존 대화 상태를 지우고 후속 녹음·조회·재생을 중단한다.

## 14. SCRUM-108 보호자 기록 조회 성능 측정

2026-12-21 KST, [SCRUM-108](https://dodamdodam.atlassian.net/browse/SCRUM-108) STEP 3.
STEP 3의 운영 코드 기준은 `0123fb6`이며, 당시 측정 도구는 `6a72206`이다. **최종안은 기존 인덱스와 발화 EXISTS를 유지하고 날짜 범위만 변경한다.**
아래 STEP 3·4는 당시 측정 기록이다. 최종 결정은 이 절의 ‘PR #114 리뷰 재검증과 최종 결정’을 따른다.
키워드 길이와 일치 빈도에 따라 GIN의 효과가 반대로 나타났다. 이 단계에서는 운영 SQL과 Flyway 이행을 변경하지 않았다.

### 재현 조건

[GuardianConversationQueryPlanTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/GuardianConversationQueryPlanTests.java)는 별도 Testcontainers DB에서 Flyway 적용 후
[실제 기록 저장소](../src/main/java/com/dodamdodam/backend/conversation/infrastructure/GuardianConversationRepository.java)를 실행한다.
기본 검사는 2계정 × 2일 × 2대화로 날짜, 순서, 추가 행, 중복, 특수문자, 소유권을 검증한다.
대량 비교는 아래 두 번째 명령으로 실행한다. 이전 Gradle 테스트 결과가 재사용되지 않도록 재실행 옵션을 유지한다.

```bash
./gradlew test --tests '*GuardianConversationQueryPlanTests' --rerun-tasks
SCRUM108_MEASURE=1 ./gradlew test --tests '*GuardianConversationQueryPlanTests' --no-daemon --rerun-tasks --info
```

- PostgreSQL 18.6 Alpine, `en_US.utf8`, shared buffers 128 MB, `pg_trgm` 1.6. 컨테이너에서만 확장을 설치했다.
- 2026-01-01부터 180일, 계정 10개에 아이 각 1명. 하루 수동 종료 1건과 자정 종료 1건으로 3,600대화다.
  대화별 순번에 따라 READY, PENDING, FAILED, EMPTY를 반복한다. EMPTY 900건을 제외한 2,700건에 각 40발화씩 총 108,000개다.
  아이별 대화 360건과 발화 10,800개이며 입력은 고정된 합성 문구와 순번으로 생성했다.
- 동일 연결과 데이터에서 `ANALYZE` 뒤 각 후보를 별도 트랜잭션으로 비교하고 롤백했다. 저장소의 SQL과 실제 JDBC 인수를
  `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`에 사용했다. 두 SQL 실험은 각각 명시한 부분만 변경했다.
  값별 계획을 보려고 `force_custom_plan`을 사용했다. 순차 스캔을 강제로 끄지 않았다.
- 기준과 후보 5종에서 각 26개 조건을 실행했다. 각 조건에서 모든 후보의 반환 DTO와 순서가 기준과 일치했고 실행계획의 최상위 행 수도 확인했다.
  목록은 화면 20개와 다음 페이지 확인용 1개까지 조회한다. 표의 행 수는 페이지에 반환된 저장소 행 수다.
- 조건별 워밍업 2회 후 5회 측정했다. 실행 시간에는 DB의 EXPLAIN 측정 부하가 포함되며 계획 수립, 네트워크,
  자바 매핑, 로그인과 PIN 검증은 제외했다. 일반 계획은 `GENERIC_PLAN`으로 구조만 확인했다.

### 조회 결과와 인덱스 판단

| 비교 대상 | 적용한 변경 |
| --- | --- |
| 기존 | V4·V6과 STEP 3 당시 저장소 SQL |
| 날짜 | ENDED 부분 B-tree `(child_id, service_date, started_at DESC, id DESC)` |
| 시간 | 기존 인덱스에서 KST 시작일 0시 이상, 종료일 다음 날 0시 미만으로 started_at 조건만 변경 |
| 대화별 | 발화 EXISTS 안에 실험용 `OFFSET 0`을 넣어 대화별 상관 조회 유지 |
| 발화 GIN | child_text, reply_text에 각각 해당 가시성이 VISIBLE 또는 REDACTED일 때만 trigram GIN 적용 |
| 전체 GIN | 발화 GIN에 ENDED·READY의 title, topic, summary용 부분 GIN 세 개를 추가 |

각 칸은 **실행 시간 중앙값(ms) / 해당 실행의 shared hit 블록 수**다. 156개 중앙 실행 모두 shared read와 임시 쓰기가 0이었다.
hit는 반복 접근을 포함한다. 반복 실험에서도 희귀어 개선과 한두 글자 무결과 지연이 재현됐다. 표에는 마지막 실험을 기록했다.

| 조건 | 행 | 기존 | 날짜 | 시간 | 대화별 | 발화 GIN | 전체 GIN |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A 목록 첫 페이지 | 21 | 0.026 / 9 | 0.019 / 9 | 0.028 / 9 | 0.018 / 9 | 0.019 / 9 | 0.017 / 9 |
| A 목록 OFFSET 320 | 21 | 0.153 / 88 | 0.129 / 88 | 0.168 / 88 | 0.124 / 88 | 0.116 / 88 | 0.116 / 88 |
| B 첫날 | 2 | 0.054 / 88 | 0.021 / 4 | 0.017 / 4 | 0.045 / 88 | 0.044 / 88 | 0.041 / 88 |
| B 첫 7일 | 14 | 0.057 / 88 | 0.023 / 7 | 0.022 / 7 | 0.046 / 88 | 0.044 / 88 | 0.044 / 88 |
| B 전체 180일 | 21 | 0.024 / 9 | 0.022 / 9 | 0.025 / 9 | 0.019 / 9 | 0.019 / 9 | 0.020 / 9 |
| B 최근 7일 하한 | 14 | 0.056 / 88 | 0.022 / 7 | 0.023 / 7 | 0.044 / 88 | 0.044 / 88 | 0.043 / 88 |
| B 첫 7일 상한 | 14 | 0.051 / 88 | 0.025 / 7 | 0.021 / 7 | 0.044 / 88 | 0.045 / 88 | 0.044 / 88 |
| C 제목 단독 2자 | 21 | 20.657 / 3877 | 20.666 / 3877 | 20.391 / 3877 | 0.940 / 831 | 57.138 / 4511 | 58.035 / 4511 |
| C 주제 단독 4자 | 21 | 21.549 / 3877 | 21.503 / 3877 | 21.735 / 3877 | 1.004 / 831 | 0.045 / 29 | 0.044 / 29 |
| C 요약 단독 3자 | 21 | 20.610 / 3877 | 21.262 / 3877 | 20.739 / 3877 | 0.966 / 831 | 0.045 / 27 | 0.047 / 27 |
| D 자녀 1자 다빈도 | 21 | 0.055 / 116 | 0.060 / 116 | 0.056 / 116 | 0.057 / 116 | 0.059 / 116 | 0.058 / 116 |
| D 자녀 2자 다빈도 | 21 | 0.056 / 116 | 0.060 / 116 | 0.059 / 116 | 0.059 / 116 | 0.058 / 116 | 0.057 / 116 |
| C 자녀 3자 다빈도 | 21 | 0.057 / 116 | 0.060 / 116 | 0.064 / 116 | 0.057 / 116 | 0.058 / 116 | 0.057 / 116 |
| C 답변 3자 다빈도 | 21 | 0.061 / 116 | 0.066 / 116 | 0.070 / 116 | 0.063 / 116 | 0.061 / 116 | 0.064 / 116 |
| C 중복 일치 | 21 | 0.052 / 88 | 0.049 / 88 | 0.049 / 88 | 0.050 / 88 | 0.047 / 88 | 0.047 / 88 |
| D 희귀어 4자 | 1 | 21.198 / 3943 | 20.766 / 3943 | 20.610 / 3943 | 6.366 / 5139 | 0.108 / 96 | 0.104 / 96 |
| D 1자 무결과 | 0 | 20.583 / 3942 | 20.187 / 3942 | 20.358 / 3942 | 6.146 / 5150 | 57.901 / 4576 | 58.853 / 4576 |
| D 2자 무결과 | 0 | 20.681 / 3942 | 20.442 / 3942 | 20.516 / 3942 | 6.212 / 5150 | 58.108 / 4576 | 58.854 / 4576 |
| D 3자 무결과 | 0 | 21.021 / 3942 | 21.029 / 3942 | 21.366 / 3942 | 6.063 / 5150 | 0.094 / 92 | 0.094 / 92 |
| D 특수문자 그대로 | 1 | 20.221 / 3943 | 20.902 / 3943 | 21.076 / 3943 | 6.004 / 5139 | 58.027 / 4577 | 58.744 / 4577 |
| E 다른 아이만 일치 | 0 | 20.629 / 3942 | 21.292 / 3942 | 20.768 / 3942 | 6.162 / 5150 | 0.231 / 362 | 0.279 / 362 |
| E 첫 7일과 희귀어 | 1 | 0.277 / 281 | 0.270 / 204 | 0.251 / 199 | 0.270 / 281 | 0.054 / 96 | 0.064 / 96 |
| E 중복 일치 OFFSET 20 | 21 | 0.070 / 171 | 0.080 / 171 | 0.073 / 171 | 0.074 / 171 | 0.074 / 171 | 0.088 / 171 |
| E 중복 일치 OFFSET 240 | 21 | 0.380 / 1078 | 0.452 / 1078 | 0.379 / 1078 | 0.370 / 1078 | 0.371 / 1078 | 0.444 / 1078 |
| 상세 메타데이터 | 1 | 0.009 / 4 | 0.010 / 4 | 0.010 / 4 | 0.010 / 4 | 0.010 / 4 | 0.012 / 4 |
| 상세 20번 이후 | 20 | 0.030 / 14 | 0.032 / 14 | 0.027 / 14 | 0.026 / 14 | 0.029 / 14 | 0.034 / 14 |

대표 조건의 5회 최솟값~최댓값(ms)은 다음과 같다. 나머지 범위는 실행 결과의 `MEASURE read`에서 확인한다.

| 조건 | 기존 | 날짜 | 시간 | 대화별 | 발화 GIN | 전체 GIN |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| B 첫날 | 0.049~0.055 | 0.019~0.026 | 0.017~0.020 | 0.045~0.052 | 0.041~0.051 | 0.041~0.051 |
| D 희귀어 4자 | 20.633~22.648 | 20.567~20.973 | 20.478~20.699 | 6.315~6.958 | 0.105~0.110 | 0.102~0.115 |
| D 2자 무결과 | 20.347~21.014 | 20.129~21.343 | 20.261~21.008 | 5.998~6.281 | 57.756~58.579 | 58.371~59.021 |
| D 3자 무결과 | 20.552~21.636 | 20.451~22.064 | 20.985~21.623 | 6.031~6.135 | 0.092~0.097 | 0.092~0.103 |
| D 특수문자 그대로 | 20.054~20.387 | 20.598~21.599 | 20.325~22.710 | 5.973~6.162 | 57.880~58.157 | 58.142~61.994 |

- **소유권·기본 정렬·상세** — 아이 10행에서 플래너는 순차 스캔을 선택했다. 기존 PK와 계정 UNIQUE를 유지한다.
  첫 페이지에는 `ix_conversations_child_started`, 발화 커서에는 `uq_turn_sequence`가 사용됐다. 같은 키의 중복 색인은 보류한다.
- **날짜** — 첫날 조회는 아이의 360행 중 358행을 버렸다. 날짜 B-tree와 기존 인덱스를 활용한 시간 조건 모두 88→4 hit였다.
  첫 7일도 88→7이었다. 현재 정렬 비용과 하루·7일 조회에서 0.04ms 미만인 절감폭을 고려해 신규 색인은 보류한다.
  시간 조건은 최대 날짜, 다음 날 경계, 잘못된 입력에 대한 계약을 별도 검증한 뒤 채택 여부를 판단한다.
- **검색** — 기본 3자 무결과의 병렬 순차 스캔은 실행 3회에 걸쳐 회당 평균 36,000행을 걸렀다. 대화별 조회는
  `uq_turn_sequence`로 360개 대화에 평균 30행씩 접근했다. 21.021→6.063ms로 줄었지만 hit는 3,942→5,150으로 늘었다.
  캐시가 차갑거나 한 아이의 기록이 길면 비용이 달라질 수 있다. `OFFSET 0`은 PostgreSQL 실행계획 비교용이므로 그대로 배포하지 않는다.
- **GIN** — 4자 희귀어는 발화 GIN 두 개의 BitmapOr로 21.198→0.108ms였다. 반면 2자 무결과에서는 두 인덱스가
  각각 86,400개와 97,200개의 후보를 반환해 20.681→58.108ms로 늘었다. 특수문자에서도 같은 현상이 나타났다.
  자주 등장하는 1~2자는 앞쪽에서 페이지를 채워 기존 순번 인덱스로도 빨랐다. 글자 수만으로 효율을 예측할 수 없다.
  메타데이터 GIN 세 개는 측정한 계획에서 선택되지 않았다. 현재 OR/EXISTS 쿼리에는 READY 제약이 명시돼 있지 않다.
- **일반 계획** — 목록의 일반 계획은 기존 구성에서 Gather와 순차 스캔, 대화별 구성에서 순번 인덱스,
  GIN 구성에서 발화 인덱스 두 개의 BitmapOr를 포함했다. 일반 계획의 실제 실행 시간과 기본 자동 전환 비율은 측정하지 않았다.

### 쓰기 비용과 적용 조건

조회 측정 후 별도의 아이 500명에게 ACTIVE 대화 한 건씩을 추가했다. 후보마다 VACUUM ANALYZE 후 같은 500건의
PROCESSING 접수와 SUCCEEDED 완료를 교대로 7회 실행하고 첫 두 회를 제외했다. 단위는 500건 일괄 실행의 중앙값과 범위(ms)다.
추가 용량은 읽기 데이터에서 후보 인덱스의 `pg_relation_size` 합계다.

| 구성 | 추가 KiB | 접수 INSERT | 완료 UPDATE |
| --- | ---: | ---: | ---: |
| 기존 | 0 | 9.169 (8.332~10.456) | 8.311 (7.920~8.494) |
| 날짜 | 256 | 10.939 (9.912~12.989) | 9.934 (9.141~12.799) |
| 발화 GIN | 5104 | 10.698 (9.981~13.075) | 12.844 (12.357~13.264) |
| 전체 GIN | 5232 | 11.195 (10.580~13.460) | 13.229 (12.939~13.610) |

발화 GIN의 완료 UPDATE 중앙값은 기존보다 약 55% 높았다. 발화 접수는 양쪽 모두 OMITTED이고 날짜 인덱스는 대화 테이블에만 있다.
후보 순서와 실행 편차가 있으므로 모든 차이를 색인 유지 비용으로 해석하지 않는다. 실제 동시 쓰기·커밋·장기 GIN 정리 비용은 별도다.

**STEP 3 당시 판단** — 당시 수치로는 새 이행을 보류한다. 우선 대화별 검색의 기본 계획 및 실제 분포를 추가 검증하고
날짜·소유권·허용문별 대체 근거를 Part 1과 합의한다. 장문 희귀 검색의 비중이 높고 지연 목표를 넘으면 발화 GIN 두 개를 재검토한다.
미종료 대화의 허용문도 색인되는 점, 운영 확장 권한과 짧은 검색어의 퇴행을 먼저 검토한다. 검색어 길이 제한이나 원문 저장은 추가하지 않는다.

### STEP 4 당시 적용 결과 (34f20d0)

2026-12-21 KST에 기존 B-tree와 순번 UNIQUE를 유지하고 `GuardianConversationRepository.listEnded`의 날짜와 발화 검색 조건을 함께 변경했다.
신규 Flyway 이행, 확장 설치, 운영 인덱스 추가는 없다. 아래는 리뷰 전 비교이며 후속 재검증에서 SQL을 수정했다.

- **날짜** — V6의 서비스 시간 제약을 전제로 `started_at`을 KST 시작일 0시 이상, 마지막 날 다음 날 0시 미만으로 제한한다.
  경계에만 `AT TIME ZONE 'Asia/Seoul'`을 적용하고 생략값은 `COALESCE`로 무한대 경계로 치환한다.
  기존 `ix_conversations_child_started(child_id, started_at DESC, id DESC)`로 첫날의 두 대화를 찾았다.
- **검색** — 발화 `EXISTS` 안의 `OFFSET 0`으로 PostgreSQL 18.6에서 대화마다 `uq_turn_sequence(conversation_id, sequence)`를
  사용하는 계획을 유도했다. 외부 페이지의 LIMIT/OFFSET과는 역할이 다르다. 소유 계정·아이·ENDED, 필드별 가시성, 리터럴 이스케이프와 정렬을 유지한다.
  PostgreSQL 버전을 바꿀 때나 이 구문을 제거할 때도 아래 측정을 반복한다.
- **스키마** — 카탈로그에서 children의 PK·계정 UNIQUE, 대화의 아이별 시작 시각과 ID 역순, 발화의 대화별 순번 UNIQUE에 대해
  유효하고 준비된 전체 행 B-tree인지 확인했다. V4·V6과 기존 이행 파일은 변경하지 않았다.

#### 기존 스키마에서 재현

```bash
SCRUM108_MEASURE=compare ./gradlew test --tests '*GuardianConversationQueryPlanTests' --no-daemon --rerun-tasks --info
```

`compare`는 확장과 후보 인덱스를 만들지 않는다. 기존 `SCRUM108_MEASURE=1`은 STEP 3의 격리된 후보 실험용이다.
동일한 3,600대화·108,000발화에서 비교군만 `6a72206` 당시의 날짜 조건·바인딩·EXISTS로 복원했다. 당시 적용군은 `34f20d0`의 SQL이며 지금은 `pr` 비교군으로 보존한다.
29개 조건의 반환 DTO 전체와 순서가 같았다. 페이지 크기 20에 다음 페이지 판별용 한 행을 더한 결과를 대조하고 실제 hasNext는 HTTP 검사로 확인했다.

아래는 STEP 4의 재실행 결과다. PostgreSQL 18.6의 값별 계획에서 준비 2회 후 5회 실행 시간 중앙값(ms)과 그 실행의 shared hit를 비교했다.
두 구성 모두 중앙 실행에서 shared read와 임시 쓰기는 0이었다. 단일 연결 합성 부하이며 API 전체 응답 시간이나 운영 목표치로 해석하지 않는다.

| 조건 | 행 | 기존 ms | 적용 ms | 버퍼 접근 횟수 |
| --- | ---: | ---: | ---: | ---: |
| A 목록 첫 페이지 | 21 | 0.027 | 0.028 | 9 → 9 |
| A 목록 OFFSET 320 | 21 | 0.163 | 0.230 | 88 → 88 |
| B 첫날 | 2 | 0.063 | 0.025 | 88 → 4 |
| B 첫 7일 | 14 | 0.058 | 0.038 | 88 → 7 |
| B 전체 180일 | 21 | 0.029 | 0.027 | 9 → 9 |
| B 최근 7일 하한 | 14 | 0.058 | 0.035 | 88 → 7 |
| B 첫 7일 상한 | 14 | 0.065 | 0.025 | 88 → 7 |
| C 제목 단독 2자 | 21 | 24.777 | 1.222 | 3877 → 831 |
| C 주제 단독 4자 | 21 | 25.350 | 1.231 | 3877 → 831 |
| C 요약 단독 3자 | 21 | 25.490 | 1.299 | 3877 → 831 |
| D 자녀 1자 다빈도 | 21 | 0.067 | 0.075 | 116 → 116 |
| D 자녀 2자 다빈도 | 21 | 0.064 | 0.072 | 116 → 116 |
| C 자녀 3자 다빈도 | 21 | 0.076 | 0.076 | 116 → 116 |
| C 답변 3자 다빈도 | 21 | 0.099 | 0.082 | 116 → 116 |
| C 중복 일치 | 21 | 0.064 | 0.054 | 88 → 88 |
| D 희귀어 4자 | 1 | 25.802 | 7.804 | 3943 → 5139 |
| D 1자 무결과 | 0 | 21.858 | 8.154 | 3942 → 5150 |
| D 2자 무결과 | 0 | 24.816 | 9.381 | 3942 → 5150 |
| D 3자 무결과 | 0 | 24.798 | 9.275 | 3942 → 5150 |
| D 특수문자 그대로 | 1 | 22.748 | 9.781 | 3943 → 5139 |
| E 다른 아이만 일치 | 0 | 26.551 | 8.821 | 3942 → 5150 |
| E 첫 7일과 희귀어 | 1 | 0.344 | 0.280 | 281 → 199 |
| E 첫날과 다빈도어 | 2 | 0.076 | 0.038 | 93 → 9 |
| E 기록 없는 날짜와 다빈도어 | 0 | 0.068 | 0.017 | 87 → 2 |
| E 최대 종료일과 다빈도어 | 21 | 0.081 | 0.053 | 88 → 88 |
| E 중복 일치 OFFSET 20 | 21 | 0.113 | 0.163 | 171 → 171 |
| E 중복 일치 OFFSET 240 | 21 | 0.532 | 0.615 | 1078 → 1078 |
| 상세 메타데이터 | 1 | 0.014 | 0.011 | 4 → 4 |
| 상세 20번 이후 | 20 | 0.049 | 0.036 | 14 → 14 |

- 3자 무결과에서 발화 테이블의 병렬 순차 스캔이 대화별 인덱스 조회로 바뀌었다.
  실행계획의 행 수와 필터 탈락 행 수에 반복 횟수를 곱해 추정한 검사량은 108,000행에서 10,800행으로 줄었다.
  다만 같은 버퍼를 반복 접근해 hit가 3,942에서 5,150으로 늘었다. 캐시가 차갑거나 특정 아이에게 발화가 집중될 때는 재측정한다.
- 깊은 검색 페이지의 중앙값은 0.532→0.615ms였다. 앞선 독립 실행도 0.453→0.482ms로 늘었다. 해당 조건의 hit는 양쪽 모두 1,078이었다.
  일치가 잦거나 OFFSET이 큰 경로의 성능까지 개선됐다고 가정하지 않는다.

#### 일반 실행계획 재사용

서버 준비문 사용을 켜고 `force_generic_plan`에서 각 조건의 워밍업 2회 뒤 5회 모두 일반 계획을 사용했는지
`pg_prepared_statements`로 확인했다. 같은 반환값을 확인한 JDBC 호출 중앙값이며 전송과 객체 매핑을 포함하므로 위 EXPLAIN 수치와 구분한다.

| 조건 | 기존 ms | 적용 ms |
| --- | ---: | ---: |
| A 목록 첫 페이지 | 0.481 | 0.258 |
| B 첫날 | 0.346 | 0.294 |
| C 중복 일치 | 21.471 | 0.337 |
| D 희귀어 4자 | 31.659 | 8.616 |
| D 3자 무결과 | 33.538 | 9.603 |
| E 첫 7일과 희귀어 | 33.724 | 0.669 |
| E 중복 일치 OFFSET 240 | 24.239 | 1.080 |

일반 계획에서도 첫날과 검색 조건의 중앙값이 감소했다. 실제 연결 풀에서 PostgreSQL이 자동으로 일반 계획을 택하는 빈도는 측정하지 않았다.

### PR #114 리뷰 재검증과 최종 결정

[리뷰 6440302669](https://github.com/DodamDodam-Capstone/backend/pull/114#pullrequestreview-6440302669)의 집중 분포 회귀를 재현했다.
**KST 날짜 경계만 `started_at`에 적용하고, 날짜 생략은 각 경계의 `?::date IS NULL OR …`로 처리한다.**
발화는 기존 `EXISTS`로 돌렸다. 내부 `OFFSET 0`은 제거하고 목록의 `LIMIT size+1 OFFSET page*size`는 유지한다.
API·스키마·인덱스·권한 검증과 허용 텍스트 범위는 바뀌지 않는다.

#### 실험 방법

- 위 `SCRUM108_MEASURE=compare` 명령은 Testcontainers에서 기존 스키마로 29가지 반환값과 순서, 일반 준비문,
  집중 표본의 무결과 검색을 검증한다. 과거 대화별 후보의 10,800행 상한을 유지한다. 같은 DB에서 대화 2,880건의 소유 아이를
  바꾼 90% 표본은 값별·일반 계획에서 최종안의 hit+read가 기존의 두 배를 넘는 회귀를 검사한다. 시간은 통과 기준이 아니다.
- 아래 수치는 **별도의 격리 실험**이다. 네트워크를 끈 PostgreSQL 18.6 Alpine, V1~V9, `en_US.utf8`, 128 MiB,
  `track_io_timing=on`, autovacuum off. 같은 seed에서 대화 삽입 시 n=1..10 중 앞 k개 그룹의 child_id만 첫 아이로 매핑했다.
  k=1/3/5/9, 180일, 3,600대화, 108,000발화, EMPTY 25%, 발화 삽입 순서는 started_at·순번·child_id다.
  같은 시각의 대화가 겹치는 합성 부하이며 실제 사용 빈도를 나타내지 않는다.
- `ANALYZE`와 `CHECKPOINT` 후 조건별 결과와 순서를 대조했다. SQL마다 `PREPARE`하고 `force_custom_plan`,
  `force_generic_plan`, `auto` 각각에서 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE`로 측정했다.
  모드별로 준비문을 새로 만들고 결과 대조 후 첫 페이지·무결과·첫 주·희귀어·20·첫날을 한 번씩 더 실행했다.
  `auto`의 실제 선택은 `pg_prepared_statements.generic_plans` 증분으로 확인했다.
- 예열은 `pg_prewarm` 후 10회, 공유 버퍼만 비운 조건은 파일을 미리 읽고 매회 `pg_buffercache_evict_relation` 후 5회,
  콜드는 매회 같은 퇴출 후 Linux `POSIX_FADV_DONTNEED`와 `mincore`로 상주 0을 확인하고 5회 측정했다.
  대상은 실험 볼륨의 children·conversations·conversation_turns와 해당 인덱스 주 파일뿐이다.
  OS 검사는 읽기 전용 볼륨에서 수행했다. 카탈로그·호스트·스토리지 캐시는 초기화하지 않았다.
- `산책`은 OFFSET 0/20/240과 240×k(일치 270×k의 약 89%, k=1은 중복 제외), `희귀단어`·`무결과`·첫날·첫 7일+희귀어는 첫 페이지다.
  조건 순서는 고정 시드 108로 섞고 SQL 시작 순서를 회차마다 순환했다. 표는 DB 실행 중앙값(ms), 시간 옆 괄호는 최솟값~최댓값이다.
  HTTP·JDBC·계획 수립·캐시 준비 시간은 제외한다. I/O는 PostgreSQL의 shared read 시간이며 물리 디스크 지연과 동일시하지 않는다.

#### 날짜와 발화 검색 분리

1차 9,300회에서 서비스 날짜 기준 기존 SQL, 무한대 경계만 적용한 SQL, 내부 OFFSET만 적용한 SQL,
둘을 합한 `34f20d0`, 무한대 경계와 `c.id IN (SELECT t.conversation_id …)` 조합을 비교했다.

| 무결과 | 기존 | COALESCE만 | OFFSET만 | 34f20d0 | IN |
| --- | ---: | ---: | ---: | ---: | ---: |
| 10% 값별 예열 | 27.688 | 27.741 | 8.479 | 8.073 | 52.411 |
| 10% 값별 콜드 | 29.946 | 29.885 | 74.652 | 74.971 | 56.769 |
| 30% 값별 예열 | 28.297 | 28.134 | 23.392 | 23.248 | 54.296 |
| 30% 값별 콜드 | 31.238 | 30.450 | 99.487 | 99.194 | 59.158 |
| 50% 값별 예열 | 27.512 | 27.698 | 36.233 | 35.948 | 53.384 |
| 50% 값별 콜드 | 29.327 | 29.214 | 117.454 | 117.385 | 57.469 |
| 90% 값별 예열 | 27.642 | 27.465 | 60.106 | 59.761 | 50.877 |
| 90% 값별 콜드 | 30.449 | 30.425 | 164.373 | 163.775 | 57.123 |
| 90% generic 콜드 | 33.523 | 166.621 | 168.531 | 166.191 | 64.118 |
| 90% auto 콜드 | 29.738 | 167.906 | 163.589 | 167.805 | 57.794 |

- 값별 계획에서 내부 OFFSET은 PostgreSQL이 전체 일치 발화를 한 번 읽어 해시로 재사용하는 선택을 막았다.
  10% 콜드에서 병렬 순차 스캔 108,000행이 대화별 bitmap 조회 360회·10,800행으로 줄어도
  hit/read는 6/3,936 → 1,122/4,028, 읽기 시간은 3.00 → 60.91ms였다. 발화가 여러 페이지에 흩어져 있기 때문이다.
  90%는 3,240회·97,200행, 23/3,975 → 41,527/4,789, 3.89 → 94.53ms였다.
  검사 행 수는 노드의 반환·필터 탈락·재검사 탈락 행에 loops를 곱한 추정치다. 인덱스 횟수는 발화 인덱스의 Index Searches다.
- **OFFSET 제거만으로는 부족했다.** 90% 일반 계획의 대화 노드 예상 반환이 기존 104행에서 무한대 경계 적용 후 5행으로 줄었다.
  날짜 미지정에도 범위 조건이 남아 발화 인덱스를 3,240회 조회했다. `IN`은 10% 예열 무결과에서도 발화 108,000행을
  순차 스캔했다. 최종안은 날짜가 없을 때의 추정치를 복구하고 값별 계획에서 지정한 날짜에만 범위 스캔을 허용한다.

#### 최종 후보 대조

2차 5,580회는 같은 조건으로 기존·리뷰 당시·최종 SQL을 다시 비교했다. 아래는 별도 표시가 없으면 값별 계획이다.

| 집중도·캐시·조건 | 기존 | 34f20d0 | 최종 |
| --- | ---: | ---: | ---: |
| 10% 예열 무결과 | 27.296 (27.04~28.83) | 8.334 (7.92~8.86) | 27.188 (27.07~27.63) |
| 10% 공유 버퍼 퇴출 무결과 | 27.893 (27.29~29.48) | 39.537 (38.28~40.16) | 27.759 (26.97~33.25) |
| 10% 콜드 무결과 | 28.367 (27.72~28.84) | 74.965 (69.51~78.64) | 28.191 (27.94~29.46) |
| 90% 예열 무결과 | 28.343 (27.45~33.57) | 64.094 (62.67~71.98) | 28.221 (27.26~40.09) |
| 90% 공유 버퍼 퇴출 무결과 | 28.042 (27.04~28.82) | 105.777 (105.17~107.96) | 28.011 (27.78~29.06) |
| 90% 콜드 무결과 | 30.144 (29.80~30.58) | 165.586 (159.02~167.40) | 29.988 (29.68~30.37) |
| 30% 콜드 무결과 | 29.809 (29.12~30.80) | 99.685 (96.96~99.80) | 30.683 (28.87~31.32) |
| 50% 콜드 무결과 | 29.751 (29.37~35.42) | 117.349 (115.25~144.65) | 30.266 (29.05~41.20) |
| 10% 예열 희귀어 | 27.474 | 8.248 | 27.213 |
| 10% 콜드 희귀어 | 28.119 | 70.831 | 28.663 |
| 90% 예열 희귀어 | 28.995 | 64.040 | 28.855 |
| 90% 콜드 희귀어 | 30.475 | 166.987 | 30.099 |
| 10% 콜드 첫날 | 0.619 | 0.206 | 0.216 |
| 90% 콜드 첫날 | 0.539 | 0.236 | 0.222 |
| 10% 콜드 첫 주 + 희귀어 | 5.434 | 3.059 | 2.966 |
| 90% 콜드 첫 주 + 희귀어 | 40.514 | 7.218 | 27.663 |
| 90% 콜드 산책 0 | 37.283 | 0.865 | 37.171 |
| 90% 콜드 산책 20 | 36.707 | 1.129 | 37.616 |
| 90% 콜드 산책 240 | 37.066 | 4.658 | 37.786 |
| 30% 콜드 산책 720 | 37.990 | 16.999 | 38.131 |
| 50% 콜드 산책 1200 | 38.951 | 20.915 | 40.361 |
| 90% 콜드 산책 2160 | 41.265 (41.05~42.05) | 33.041 (32.55~33.33) | 41.656 (40.94~42.71) |
| 90% generic 콜드 첫날 | 3.986 | 0.282 | 4.817 |
| 90% generic 콜드 무결과 | 32.538 (31.85~33.26) | 170.706 (170.15~174.78) | 32.380 (31.81~34.67) |
| 90% generic 콜드 산책 2160 | 27.247 | 57.647 | 27.253 |
| 90% auto 콜드 첫날 | 0.591 | 0.257 | 0.226 |
| 90% auto 콜드 무결과 | 30.775 (29.98~37.71) | 173.416 (169.41~229.67) | 30.312 (30.01~32.46) |
| 90% auto 콜드 산책 2160 | 41.295 | 57.435 | 40.945 |

- 90% 콜드 무결과에서 리뷰의 7.5배와 같은 방향으로 약 5.5배가 나왔다. 2차 값별 계획에서 최종안은 대화 3,240행,
  발화 108,000행, 발화 인덱스 검색 0회, hit/read 23/3,975로 기존과 같았다. PR의 읽기 95.2ms는 최종 3.9ms로 줄었다.
  10% 예열에서 1만여 발화만 읽던 장점과 90% 다빈도어에서 첫 일치 시 중단하던 장점은 포기한다.
  분포·검색 빈도·캐시 적중률에 관한 운영 근거 없이 상관 조회를 고정하지 않는다.
- 90% 콜드 2160에서 **값별 계획은 리뷰와 달리** PR이 더 빨랐다. 240에서 2160으로 갈 때 발화 인덱스 접근은
  270→2,187회다. 2160에서 PR의 일반 계획은 bitmap으로 1,530블록을 읽고 값별 계획은 Index Scan으로 1,057블록을 읽었다.
  `auto`에서 PR은 일반 계획, 최종은 값별 계획을 사용했다. 90% 콜드 2160의 방향이 계획마다 달라 단일 측정값을 일반화하지 않는다.
- 최종안의 값별 첫날 조회는 10%에서 검사 대화 360→2행, read 88→4였다. 강제 일반 계획은 생략 가능 조건 때문에
  날짜를 인덱스 범위에 넣지 못했다. 90% 예열 첫날은 기존 0.258, PR 0.050, 최종 0.929ms로 최종안이 느리다.
  2차 `auto`에서 PR은 모든 분포에서 일반 계획, 최종은 모두 값별 계획이었다. 기존 SQL은 90%만 값별 계획이었다.
  실제 연결 풀의 바인딩 순서와 계획 선택 빈도는 다를 수 있다.

10% 예열 `산책` OFFSET 240은 SQL별 600회씩 별도로 순환했다. 5종 모두 대화 360행·발화 인덱스 270회·hit 1,078회였다.

| 조건 | 기존 | COALESCE만 | OFFSET만 | 34f20d0 | 최종 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 10% 예열 240 | 0.419 (0.37~0.98) | 0.420 (0.37~0.73) | 0.418 (0.37~0.80) | 0.423 (0.37~0.73) | 0.419 (0.37~0.72) |

STEP 4의 +0.083ms를 일관된 회귀로 판단할 근거는 없었다. 페이지가 깊어지면 건너뛸 결과도 계산해야 한다.
운영에서 분포별 검색 빈도, 일반 계획 비율, p95와 읽기량을 먼저 확인한다. 다빈도어와 날짜가 좁은 검색의 비용이 높다면
질의 분리를 재검토한다. 상세와 달리 목록 커서는 page 계약 변경이 필요하고 희귀어 전체 검사 비용은 해결하지 않는다.
신규 날짜 인덱스는 기존 키와 효과가 겹친다. 이번 `SCRUM108_MEASURE=1` 재실행에서도 발화 GIN은 희귀어에 유리했으나
(21.877→0.117ms), 두 글자 무결과는 20.884→63.103ms였다. 완료 UPDATE 500건은 기존 12.279ms(10.639~17.440),
발화 GIN 11.925ms(11.280~12.523)로 STEP 3의 55% 증가는 재현되지 않았다. 쓰기 비용은 동시 부하에서 다시 검증한다.
짧은 검색어 회귀와 확장·저장 공간 비용을 근거로 pg_trgm은 보류한다.

### Part 1과 FE 인계

- [SCRUM-149](https://dodamdodam.atlassian.net/browse/SCRUM-149) 목록은 KST 시작일로 필터링하고 시작 시각·ID 내림차순으로 정렬한다.
  같은 날 여러 대화가 가능하며 페이지는 0부터 시작한다. EMPTY도 포함하고 READY 외에는 title·topic·summary가 명시적 null이다.
- [SCRUM-150](https://dodamdodam.atlassian.net/browse/SCRUM-150) 상세는 sequence 오름차순이다. 다음 페이지는 반환된 nextAfterSequence를 그대로 넘긴다.
  마지막 페이지는 hasNext=false, nextAfterSequence=null이다. [성공](../src/test/resources/com/dodamdodam/backend/conversation/dto/turn-succeeded.json)·[실패](../src/test/resources/com/dodamdodam/backend/conversation/dto/turn-failed.json)·[비공개](../src/test/resources/com/dodamdodam/backend/conversation/dto/turn-omitted.json) 예시에서 OMITTED인 필드는 null로 유지한다.
- [SCRUM-151](https://dodamdodam.atlassian.net/browse/SCRUM-151) 매 요청에서 로그인·소유권·PIN을 확인한다. 본문 전송 전 잠금이 만료되면
  403 GUARDIAN_UNLOCK_REQUIRED가 반환되며 이전 성공 내용을 표시하지 않는다. 실제 브라우저 연동은 FE 검증으로 남는다.
- Jira·PR 검토 시 Part 1과 기존 인덱스를 유지하는 근거를 확인한다. 소유권 키는 이미 존재하며 날짜 범위는 기존 인덱스를 활용할 수 있다.
  짧은 검색어 퇴행과 저장 공간 비용을 고려해 GIN은 보류한다. 운영상 요구가 달라지면 검색 분포와 동시 쓰기부터 재측정한다.

## 15. SCRUM-217 개인화 문서 저장 기반

[SCRUM-217](https://dodamdodam.atlassian.net/browse/SCRUM-217) · [GitHub Issue #117](https://github.com/DodamDodam-Capstone/backend/issues/117).
DB 구조는 [ERD §3.3](p0/Integrated_ERD_Design.md#33-children)을 따른다. SCRUM-87은 §16의 Mock 발화 요청에 이 조회를 사용한다. 요약 응답 검증과 문서 교체는 SCRUM-107 범위다.

### 내부 조회와 조건부 교체 사용법

[ChildRepository](../src/main/java/com/dodamdodam/backend/child/infrastructure/ChildRepository.java)는 아이 ID를 받는 내부 저장소다. 인증·소유권·업무 접근 검증은 호출자가 먼저 수행한다.
문서는 별도 [ChildPersonalizationDocument](../src/main/java/com/dodamdodam/backend/child/dto/ChildPersonalizationDocument.java)로 다루며 공개 ChildView·Home·ChildContext에 포함하지 않는다. 공개 API·로그·예외 응답에 문서 원문을 노출하지 않는다.

| 진입점 | 입력·결과 계약 |
| --- | --- |
| `findPersonalizationDocument(UUID childId)` | `Optional<ChildPersonalizationDocument>` 반환. 빈 Optional은 아이 미존재. 객체가 있고 `personalizationDocument()`가 null이면 아이는 존재하지만 문서 미생성. 문자열이면 조회 시점의 최신 전체 문서 |
| `replacePersonalizationDocument(UUID childId, String expectedDocument, String newDocument)` | `expectedDocument`는 AI 요청에 실제로 보냈던 원래 값이며 null 가능. `newDocument`는 호출자가 검증한 전체 문서. 단일 UPDATE의 영향 행이 1이면 true, 0이면 false |

비교와 교체는 `WHERE id = ? AND personalization_document IS NOT DISTINCT FROM ?` 조건의 단일 UPDATE로 수행하며 NULL끼리도 일치한다.
true는 문장 실행 시 교체 성공을 뜻하고 호출자 트랜잭션의 최종 커밋을 보장하지 않는다. false는 아이 미존재 또는 현재 문서 불일치다. 저장 장애는 [ChildException](../src/main/java/com/dodamdodam/backend/child/exception/ChildException.java)으로 전달하며 충돌 false로 바꾸지 않는다.
`newDocument=null`은 DB 접근 전에 고정 메시지의 NullPointerException으로 거부한다. 기존 문서를 삭제하지 않는다.
문자열 정규화·자동 절단·허용 여부·형식·토큰 한도·요약 상태/기한 검증은 저장소가 수행하지 않으며 후속 호출자의 책임이다.

### SCRUM-87·107 연결 책임과 갱신 정책

- **SCRUM-87:** 매 BE–AI 발화 요청 문맥 구성 시 최신 문서를 조회하며 현재 요청은 P0 Mock에 전달한다. 미존재 아이는 기존 접근 오류 계약을 따른다. 미생성 문서는 `personalizationDocument=null`로 명시한다. 기존 nickname·관심사·허용 이력과 함께 전달하고 발화 응답으로 문서를 갱신하지 않는다.
- **SCRUM-107:** 요약 요청 직전에 읽은 원래 문서를 요청에 보내고 결과 비교용으로 보존한다. 결과 반영 직전에 최신 값을 다시 읽어 `expectedDocument`로 대체하지 않는다. 요청·대화 식별자, PENDING, 원래 deadline, title/topic/summary 저장·표시 허용 및 형식을 검증해 READY를 확정할 수 있을 때만 문서 갱신을 검토한다. 문서 상태 UPDATED, saveAllowed/reuseAllowed 모두 true, 전체 문자열의 형식·토큰 한도 통과 여부도 호출자가 검사한다.

AI 호출 중에는 DB 트랜잭션·잠금을 유지하지 않는다. 응답 반영은 기존 상위 잠금 순서(계정·보안 문맥 → children → conversations → turn/link/audio)를 지키는 짧은 호출자 트랜잭션에서 수행하고 필요한 잠금 후 DB 현재시각으로 원래 기한을 다시 검사한다. 유효한 세션 요약 저장과 조건부 문서 교체를 같은 트랜잭션에 연결하는 작업은 SCRUM-107에 남아 있다. 저장소는 자체 트랜잭션 경계나 요약 저장을 새로 만들지 않는다.

| 결과 | 세션 요약·문서 처리 책임 |
| --- | --- |
| 유효 요약 + 적격 UPDATED + 기존 문서 일치 | 요약 READY 저장과 전체 문서 교체를 함께 커밋 |
| 유효 요약 + 기존 문서 불일치 | 요약 READY는 저장하고 문서 교체를 생략. 현재 최신 값 유지. 문서 충돌을 요약 FAILED로 처리하지 않음 |
| 유효 요약 + UNCHANGED/문서 FAILED/문서 검증 실패 | 요약 READY는 저장하고 기존 문서 유지. 응답 text=null은 삭제 지시가 아님 |
| 요약 실패·기한 만료·허용 입력 없음 | 기존 FAILED/EMPTY 계약에 따라 처리하고 문서 유지 |

값 기반 비교만 제공하며 별도 버전·이력 추적은 없다. 충돌 결과의 자동 병합·재생성·AI 재호출·요약 작업 큐/순차 처리는 현재 범위에 포함하지 않는다.

## 16. SCRUM-87 음성 발화 접수와 AI 요청

공개 API 경로와 응답 스키마는 [음성 API §7.4](p0/api/07-voice.md#section-7-4)를 따른다.
아래는 P0에서 적용한 구현 정책이며, 통합 명세의 미확정 항목과 실제 구현의 차이를 포함한다.

### 구현 정책

| 항목 | 적용 기준 |
| --- | --- |
| 음성 입력 | WebM/Opus 실제 디코딩 검증. 파일당 10 MiB(10,485,760바이트) 이하, 음성 길이 30초 이하. `audio`와 `clientRequestId`만 허용한다. 파일명과 multipart boundary는 원본 해시 계산에서 제외한다. |
| WebM 패딩 | `webm`과 `A_OPUS` 뒤의 0 바이트와 Segment 앞뒤의 유효한 Void를 허용한다. FFmpeg 검증용 사본에서만 Segment 바깥의 Void를 제외한다. 해시 계산과 AI 요청에는 원본을 쓴다. |
| multipart 헤더 | boundary 값은 RFC 2046 §5.1.1을 따른다. 잘못된 값은 `415`, 생략하거나 본문의 경계와 다르면 `400`이다. 메일 헤더처럼 보이는 경계도 문자 그대로 사용한다. UUID 파트의 charset은 생략하거나 UTF-8 또는 US-ASCII를 지정한다. 오디오 파트에 codecs를 명시하면 Opus만 허용한다. |
| 원본 헤더 검사 | `Accept`와 각 `Content-Type`에서 매개변수 등호 앞뒤 공백·탭을 거절한다. 인용 문자열 안의 공백·등호는 유지한다. Spring과 Tomcat의 파일 파트 판정이 다르면 `400`을 반환한다. |
| 응답 형식 | `Accept`를 생략하면 UTF-8 JSON을 허용한다. 문자셋의 작은따옴표는 이름에 포함하며 지원하지 않는 문자셋이나 프로필을 지정한 범위는 제외한다. 단독 `*`처럼 문법이 잘못됐거나 일치하는 범위가 없거나 가장 구체적인 일치 범위의 `q`가 0이면 저장·AI 호출 전에 본문 없이 `406`을 반환한다. 같은 키로 다시 요청할 수 있다. |
| 파트 구조 | Tomcat이 내부 파일을 읽기 전에 중첩 `multipart/mixed`를 거부한다. 이름 없는 파트 등 누락을 확인하기 위해 원본의 파트 수와 본문 길이 합계를 파서 결과와 대조한다. 구조 오류는 `400 VALIDATION_FAILED`를 반환한다. |
| 구분자와 크기 | 줄 시작의 첫 구분자부터 Tomcat에 전달한다. 앞 설명문, 구분자 줄 끝의 공백과 탭, 종료 줄 뒤의 데이터도 전체 요청 한도 11 MiB에 포함한다. 개별 파트의 `Content-Length`는 무시하며 파트 헤더 크기와 실제 음성 크기 한도는 유지한다. |
| 접수 순서 | 최상위 전송 형식·크기와 CSRF·로그인 확인 → 슬롯 확보 후 경로·파트 구조·UUID·바이트 한도 검증 및 해시 계산 → 잠금 후 접근·기존 키/해시·새 키의 처리 중 충돌 확인 → 충돌 없는 새 키의 잠금 밖 음성 검증 → 잠금 후 접근·키·충돌 재검사 및 최초 접수 커밋. |
| 발화 처리 기한 | `TURN_PROCESSING_TIMEOUT=20s`를 명시한다. 최초 접수 시 계산한 `processing_deadline_at`을 AI에 전달하며 재전송 시에도 유지한다. 기한 도달 시 조건부 `FAILED/AI_TIMEOUT`을 적용한다. |
| 기존 키·충돌 | 동일 키·동일 해시는 기존 `202` 또는 `200`을 재사용하고, 동일 키·다른 해시는 `409 IDEMPOTENCY_CONFLICT`를 반환한다. 새 키에 다른 `PROCESSING` 발화가 있으면 오디오 파트 MIME·디코딩·길이 검사 전에 `409 TURN_IN_PROGRESS`를 반환하고 기존 발화 ID와 기한을 유지한다. |
| 접수 전 오류 | 잘못된 multipart와 파트 헤더·개수·비파일 폼 필드 한도 초과는 `400 VALIDATION_FAILED`, 음성 파일·전체 요청 크기 초과는 `413 AUDIO_TOO_LARGE`다. 충돌이 없는 새 키의 음성 검사에서는 30초 초과를 `400 VALIDATION_FAILED`, 미지원 오디오 MIME·손상 음성을 `415 AUDIO_FORMAT_UNSUPPORTED`로 반환한다. 디코더 실행 환경 장애에는 기존 공통 예외 처리 정책을 적용한다. |
| 접수 후 오류 | BE 내부 문맥 조회 실패 시 AI 호출 없이 기존 `AI_UPSTREAM_FAILED`를 적용한다. 기한에 도달한 경우 `AI_TIMEOUT`을 우선한다. 내부 문맥 조회 실패와 AI 장애는 로그에서 구분하며 문맥 원문은 노출하지 않는다. |
| AI 요청 및 응답 | 최초 접수 커밋이 완료된 신규 발화만 Mock AI를 한 번 호출한다. Mock 성공 후 `PROCESSING`을 유지한다. `202` 응답에는 `turnId`, `clientRequestId`, `status`, `statusUrl`을 제공한다. 동일 키·동일 해시의 완료된 요청은 접근 권한 재검사 후 저장 결과를 `200`으로 반환한다. |
| AI 문맥 | 단일 읽기 스냅샷에서 닉네임·관심사, 이전 READY 요약 최대 3개, 현재 세션의 이전 허용 발화 및 최신 개인화 문서를 조회한다. |
| 문맥 재사용 | 발화와 답변을 독립적으로 판정한다. 저장·표시가 모두 허용된 VISIBLE 원문 또는 REDACTED 가공문만 사용한다. OMITTED, 허용 정보 누락, 저장·표시 미허용 필드는 제외한다. 개인화 문서는 기존 저장·재사용 허용 기준을 따른다. |
| 토큰 검증 | AI 서버가 발화 문맥 16,000토큰 및 개인화 문서 1,000토큰의 계수·한도 검증을 담당한다. BE 토크나이저는 구현하지 않는다. 토큰 초과 응답은 Mock으로 검증하며 최종 공개 오류 매핑은 SCRUM-104에서 인수한다. |

공개 응답 스키마와 오류 코드는 기존 계약을 사용하며 접수 순서는 [음성 API §7.4](p0/api/07-voice.md#section-7-4)와 [OpenAPI](p0/Integrated_OpenAPI.yaml)에 명시한다.

### 완료 조건 및 검증 근거

| 조건 | 검증 내용 |
| --- | --- |
| 접근 권한 검증 | 로그인·소유권·CSRF·현재 세션 연결·ACTIVE 상태 및 응답 직전 접근 권한 재검사. 재전송 만료 갱신 중 세션이 삭제되면 401, 이용 시간이 끝나면 403을 반환한다. |
| 음성 입력 검증 | 실제 WebM/Opus 디코딩, SeekHead와 Void 조합, 7트랙의 30초 경계, 용량 한도, 손상·위장 파일 및 잘못된 multipart 거부 |
| 오류 우선순위 | 손상·미지원 MIME·30초 초과 요청은 다른 발화가 처리 중이면 추가 디코딩·저장·AI 호출 없이 `409`를 반환하고 기존 ID·기한을 유지한다. 충돌이 없는 대화에서는 각각 `415`, `415`, `400`을 반환한다. |
| 접수 및 AI 호출 | 서버 순번 발급, PROCESSING 커밋 후 신규 요청 1회 호출, 중복·커밋 실패·문맥 조회 실패 시 호출 0회 |
| 문맥 조회 | 단일 스냅샷의 일관성, 필드별 재사용 정책, 동시 갱신 및 AI 요청 중 DB 잠금 해제 |
| 응답 계약 | 202 필수 필드·statusUrl 검증, 동일 키의 완료 결과 반환 |
| 처리 기한 | HTTP 재전송에서 접근 권한과 동일 키·해시를 확인하면 디코딩 전후 어느 조회에서든 최초 기한에 도달한 발화를 쿠키 갱신 전에 `FAILED/AI_TIMEOUT`으로 커밋한다. 갱신 중 로그아웃해도 만료는 유지되고 다른 연결 세션은 이용 시간 안에 새 키로 다음 발화를 접수할 수 있다. 응답 검증에서 처음 만료를 확인해도 먼저 커밋한 뒤 전달 권한을 재검사한다. 반복 만료나 늦은 AI 결과로 최초 기한과 확정 상태를 바꾸지 않는다. |
| 자정 경계 | 발화 접수와 응답 재검사에서 자정을 관측한 미종료 대화는 최초 403을 유지한다. 처리 기한이 남으면 CLOSING, 남지 않으면 ENDED로 전환하고 적격 연결마다 실제 종료 시각부터 600초간 복구를 허용한다. 종료 후 발화 재전송은 409이며 복구 기한을 연장하지 않는다. |

주요 테스트:

- [VoiceTurnPostTests](../src/test/java/com/dodamdodam/backend/conversation/api/VoiceTurnPostTests.java)
- [VoiceTurnJsonRequestTests](../src/test/java/com/dodamdodam/backend/conversation/api/VoiceTurnJsonRequestTests.java)
- [VoiceAudioValidatorTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/VoiceAudioValidatorTests.java)
- [VoiceAudioValidatorIntegrationTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/VoiceAudioValidatorIntegrationTests.java)
- [AiTurnContextServiceTests](../src/test/java/com/dodamdodam/backend/conversation/application/AiTurnContextServiceTests.java)
- [AiTurnGatewayTests](../src/test/java/com/dodamdodam/backend/conversation/infrastructure/AiTurnGatewayTests.java)
- [TurnAcceptanceTests](../src/test/java/com/dodamdodam/backend/conversation/application/TurnAcceptanceTests.java)
- [TurnResultTests](../src/test/java/com/dodamdodam/backend/conversation/application/TurnResultTests.java)

### 후속 Task 인계

| Task | 인계 범위 |
| --- | --- |
| [SCRUM-89](https://dodamdodam.atlassian.net/browse/SCRUM-89) | 기존 키·해시 검사 재사용, 중복 요청·응답 유실·순번 제어 |
| [SCRUM-104](https://dodamdodam.atlassian.net/browse/SCRUM-104) | AI 성공·부분 실패 결과 매핑, 필드별 허용 정책 및 공개 오류 응답 처리 |
| [SCRUM-105](https://dodamdodam.atlassian.net/browse/SCRUM-105) | 임시 음성 저장·전달·만료·삭제 및 별도 음성 허용 검사 |
| [SCRUM-106](https://dodamdodam.atlassian.net/browse/SCRUM-106) | 발화 ID·요청 ID별 상태 조회 및 statusUrl 연결 |
| [SCRUM-110](https://dodamdodam.atlassian.net/browse/SCRUM-110) | 만료 후보 조회, 주기적 만료 실행 및 서버 재시작 복구 |
| [SCRUM-145](https://dodamdodam.atlassian.net/browse/SCRUM-145) | 실제 AI 서버 인증·호출 및 연동 검증 |

SCRUM-110 구현 전에는 기한이 지난 발화가 `PROCESSING` 상태로 남을 수 있으며, 정리되기 전까지 새 발화가 `409 TURN_IN_PROGRESS`를 반환할 수 있다.
기존 `expireOverdue()`를 재사용하며 자동 만료 실행과 재시작 복구는 SCRUM-110에서 구현한다.

### 과거 로컬 검증 결과

아래 수치는 [`cf9466c`](https://github.com/DodamDodam-Capstone/backend/commit/cf9466cb7ceb0636c07f89e3ac44a15b0e98b2c8)에 처음 기록된 로컬 검증 결과다.
당시 Gradle 실행 OS는 남아 있는 기록에서 확인되지 않는다.

| 검증 항목 | 결과 |
| --- | --- |
| SCRUM-87 대상 테스트 | 184건 통과 |
| 전체 Gradle `clean check` | 2,300건 통과, 실패·건너뜀 0건 |
| 로컬 Linux에서 실행한 CI 스크립트 | 46건 통과 |
| PostgreSQL ERD 검사 | 193건 통과 |
| API·OpenAPI 계약 검사 | 24개 경로·26개 operation·61개 스키마 통과 |
| Docker·Compose | 이미지 빌드, 비루트 FFmpeg 디코딩, 앱·DB 기동 및 health UP 확인 |

### PR #122의 Backend CI 기록

[Backend CI](https://github.com/DodamDodam-Capstone/backend/actions/runs/52751421019/job/163269070944)는 Ubuntu 26.04에서 PR HEAD `49329ee`와 대상 `bf444602`의 병합 검사용 커밋 `018351a25c767437b2acd1084a6d7bbe19801283`으로 `./gradlew clean check --no-daemon`을 통과했다.
해당 실행의 로그와 공개된 산출물에서 JUnit 테스트 합계와 건너뜀 건수는 확인되지 않았다. 현재 테스트에는 OS별 제외 조건이 있다.

### 미실행 및 후속 검증

- 실제 AI 서버 인증·호출·토큰 계수 검증
- 브라우저 녹음·재생 검증
- 자동 만료 및 서버 재시작 복구 검증
- 위 CI 실행 이후 변경 사항의 원격 GitHub Actions 검증 및 PR 리뷰
- 원문 자료 부재에 따른 명세 원문 해시·버전 간 스키마 대조

환경 설정 및 검증 재실행은 [개발 환경 §3.4](DEVELOPMENT_SETUP.md#34-음성-검증-도구)를 따른다.
