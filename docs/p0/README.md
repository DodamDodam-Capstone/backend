# P0 통합 설계 v3.1

2026-10-03 확정 정책을 반영한 개발 기준 문서입니다. 제품 구현 완료 또는 운영 적용을 의미하지 않습니다. 기존 루트 README의 환경·OAuth 구성 설명과 별개로 **P0 제품 범위와 계약은 이 문서 묶음**을 따릅니다. Kakao는 P0에서 제외합니다.

## 읽는 순서

1. [확정 결정 기록](Decision_Record.md)
2. [공통 요구사항](requirements/P0_Common_Spec.md), [Part 1](requirements/P0_Part1.md), [Part 2](requirements/P0_Part2.md)
3. [통합 API 목차·기능별 명세](Integrated_API_Spec.md), [OpenAPI 3.0.3](Integrated_OpenAPI.yaml)
4. [통합 ERD·데이터 사전·DDL](Integrated_ERD_Design.md)
5. [API 다이어그램](api/09-diagrams.md), [SVG 목록과 원문 해시](support/diagrams/manifest.json)

2026-10-06: 긴 통합 API를 기능별 본문 10개와 JSON 스키마 7개로 분할했습니다. 계약 v3.1과 기존 절 번호를 유지하며 전체 목차에서 각 API·스키마로 이동할 수 있습니다.

요구사항은 담당 범위와 인수 기준, 결정 기록은 정책 근거, 기능별 API·스키마와 ERD는 상세 계약을 관리합니다. 중복된 상세 설명은 해당 기준 문서의 링크로 연결합니다.

API는 24개 경로·26개 operation·61개 schema를 유지합니다. 현재 ERD는 SCRUM-217의 `children.personalization_document TEXT NULL`을 반영한 13개 테이블·117개 컬럼입니다(2026-12-25). 공개 API/OpenAPI 계약은 변경하지 않았으며 이전 116컬럼 검증은 당시 이력으로 보존합니다. API 담당은 각 operation의 `x-owner`와 명세에 표시합니다. SCRUM-217의 내부 저장 기반 사용법과 SCRUM-87·107의 후속 책임은 [대화 인계서 §14](../CONVERSATION_HANDOFF.md#14-scrum-217-개인화-문서-저장-기반)를 따릅니다. D13/D14 전체 확정 상태나 D17 운영값을 이번 저장 기반 구현으로 완료 처리하지 않습니다.

GitHub에서는 각 문서의 Mermaid 또는 SVG를 확인합니다. 통합 HTML 사본은 별도로 관리하지 않습니다. Mermaid 원문 32개와 렌더된 SVG의 연결은 manifest로 검증합니다. 아래 도식은 별도 FE 전달서에서 공통 참고 도식만 옮긴 것입니다.

## 저장소 게시 범위

요구사항·API·ERD·결정 기록·다이어그램·검증 도구만 게시합니다. Handoff는 별도 전달하며 PDF·ZIP·Jira 작업 보고서·과거 원문은 포함하지 않습니다. OpenAPI의 `x-source-manifest`는 통합 전 원문 파일명과 SHA256 출처 기록이며 현재 요구사항 파일의 해시가 아닙니다.

## 검증 재실행

저장소 루트에서 별도 Python 가상환경에 `PyYAML`, `openapi-spec-validator`, `openapi-schema-validator`, `jsonschema`를 설치한 뒤 실행합니다. 제품 의존성은 변경하지 않습니다.

```sh
python docs/p0/support/validate_contract.py
```

이 검사는 OpenAPI 구조·예시·거부 사례·업무 의미·DB JSON/DTO 대응·문서 링크·32개 Mermaid 원문 해시와 SVG XML을 검증합니다. SCRUM-217의 13테이블·117컬럼과 개인화 문서의 TEXT·NULL 허용·DEFAULT 없음도 검사합니다. 공개 API만 확인하는 `python docs/p0/support/validate_contract.py --api-only`는 DB·문서 전체 검증을 대체하지 않습니다. 실제 HTTP 서버, 브라우저, AI 연동 또는 SVG 재렌더를 실행하지 않습니다. 원문은 배포하지 않으므로 원문 SHA 및 원문 schema 대조는 미실행으로 표시합니다. 원문을 별도로 보유한 경우 `docs/p0/sources/` 아래 원래 파일명으로 두어 비교할 수 있으나 원문을 커밋하지 않습니다. 과거 v2 비교 역시 해당 자료가 없으면 수행되지 않습니다.

빈 PostgreSQL 검증 DB에서 [ERD §12.3 명령](Integrated_ERD_Design.md#123-최종-ddl의-실제-검증-결과)으로 현재 DDL과 [검증 SQL](support/validate_erd.sql)을 함께 실행합니다. 현행 117컬럼·193건, SCRUM-82를 반영한 116컬럼·187건과 이전 115컬럼·184건 결과는 같은 절에 구분해 기록합니다. 과거 검증은 당시 커밋의 DDL과 검증 SQL을 함께 사용합니다.

## 대화 종료 확인 도식

<!-- diagram: fe-conversation-lifecycle -->
```mermaid
flowchart TD
    Home[Home 시간과 상태] --> Ready{진입 가능}
    Ready -->|아니오| Notice[시간외 또는 종료 마무리 안내]
    Ready -->|예| Active{ACTIVE ID 존재}
    Active -->|예| Resume[전체 허용 발화 resume]
    Active -->|아니오| Start[새 키로 새 대화 및 고정 첫 인사]
    Resume --> Voice[음성 입력 및 허용 답변]
    Start --> Voice
    Voice -->|화면 이탈| Home
    Voice -->|이야기 마치기 또는 자정| Stop[입력 재생 내용 차단]
    Stop --> End[end 확인]
    End -->|202| Wait[Retry-After 뒤 같은 end]
    Wait --> End
    End -->|200 ENDED| Home
    Notice --> Home
```
