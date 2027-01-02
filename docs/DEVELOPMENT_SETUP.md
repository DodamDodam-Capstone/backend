# Backend 개발환경 설치·실행 가이드

이 문서는 새 팀원이 IntelliJ IDEA에서 DodamDodam Backend를 실행하고,
PostgreSQL·Google/Kakao 로그인·테스트·Docker 구성을 같은 방식으로 사용할 수
있게 만드는 기준 문서입니다.

설치 절차 정리일은 **2026-10-06**입니다. 실제 버전은 체크아웃한 브랜치의 설정 파일을 기준으로 합니다. AWS 배포, 운영 인프라, RAG, 벡터 검색은 이
설정의 범위가 아닙니다.

## 1. 최종 선택과 안정성 판단

| 구분 | 고정 값 | 선택 이유 |
| --- | --- | --- |
| IDE | IntelliJ IDEA `2026.2` 권장, `2025.2` 이상 | Java 25 지원과 Spring·Gradle 분석 안정성 |
| Group ID | `com.dodamdodam` | 팀이 소유한 조직명을 역도메인 형식으로 표현 |
| Artifact | `dodamdodam-backend` | 저장소와 빌드 산출물의 역할을 명확히 표현 |
| Base package | `com.dodamdodam.backend` | 다른 컴포넌트와 충돌하지 않는 Backend 경계 |
| Spring Boot | `4.1.1` | 공식 stable이며 Boot 4.1의 첫 버그 수정 릴리스 |
| Java | `25` LTS | Boot 4.1 지원 범위이고 장기지원 버전 |
| JDK 배포판 | 개발 PC는 Oracle OpenJDK/Temurin 25, CI·Docker는 Temurin 25 | Java major를 통일하고 OS별 배포판 선택은 허용 |
| Build | [Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties) + Kotlin DSL | Java 25 실행 지원, 설치 버전 차이 제거 |
| Database | PostgreSQL `18.6` | 지원 중인 최신 major의 최신 patch |
| Schema | Flyway + Hibernate `validate` | 명시적·재현 가능한 스키마 변경 |
| Authentication | OAuth 2.0 Authorization Code + OIDC | Google/Kakao의 검증된 사용자 식별 정보 사용 |
| Browser session | 서버 세션 + HttpOnly 쿠키 | 초기 웹 서비스에서 토큰 노출 면적을 줄임 |
| Local infrastructure | Docker Compose | 팀원별 PostgreSQL 설치 차이를 제거 |
| Integration test | Testcontainers PostgreSQL 18.6 | 실제 DB와 다른 H2 동작 차이를 방지 |

Spring Boot 4.1.1은 Java 17부터 26까지, Gradle 8.14 이상 또는 9.x를 공식
지원합니다. Wrapper는 Java 25 실행 기준으로 구성합니다. 따라서 이 조합은
각 프로젝트의 공식 호환 범위 안에 있습니다.

Oracle OpenJDK 25는 이 프로젝트에서 사용해도 됩니다. 로컬 JDK vendor가 Oracle이고
CI·Docker가 Eclipse Temurin이어도 모두 표준 Java 25 바이트코드와 API를 사용하므로
문제가 되지 않습니다. 팀의 필수 통일 기준은 **vendor가 아니라 Java major 25**입니다.
vendor 전용 JVM option이나 JDK 내부 API에는 의존하지 않습니다.

PostgreSQL은 `latest` 태그가 아니라 `18.6` patch를 고정했습니다. major를
자동으로 올리면 데이터 디렉터리 형식이 바뀔 수 있기 때문입니다. 보안·버그 수정
patch는 Dependabot PR에서 검증 후 반영합니다.

## 2. 저장소 구조

```text
backend/
├── AGENTS.md                     # Codex 등 공통 에이전트 규칙
├── CLAUDE.md                     # AGENTS.md를 불러오는 Claude Code 진입점
├── build.gradle.kts              # 의존성과 Java toolchain
├── settings.gradle.kts
├── gradlew, gradlew.bat
├── gradle/wrapper/               # 브랜치에 고정된 Gradle Wrapper
├── gradle/gradle-daemon-jvm.properties # Gradle Daemon Java 25 기준
├── compose.yaml                  # PostgreSQL, 선택적 app 컨테이너
├── Dockerfile                    # Java 25 멀티 스테이지 이미지
├── .env.example                  # 커밋 가능한 환경변수 템플릿
├── src/main/java/com/dodamdodam/backend/
│   ├── DodamDodamBackendApplication.java
│   └── global/
│       ├── auth/                 # 공통 인증 HTTP 진입점
│       └── config/               # OAuth, Security, CORS 설정
├── src/main/resources/
│   └── application.yml
└── src/test/java/com/dodamdodam/backend/
    └── ...                       # PostgreSQL Testcontainers 통합 테스트
```

기능 코드는 앞으로 `com.dodamdodam.backend.<feature>` 아래에 둡니다. 예를 들어
회원 기능은 `com.dodamdodam.backend.member`이고, 기능이 커질 때만 그 아래를
`api`, `application`, `domain`, `infrastructure`로 나눕니다.

## 3. 필수 도구

### 3.1 JDK 25

JDK 25를 설치합니다. 현재 macOS Apple Silicon 개발 장비의 **Oracle OpenJDK 25
aarch64**는 적합하며 교체할 필요가 없습니다. Windows 팀원은 Temurin 25 또는
Oracle OpenJDK 25의 **Windows x64** 패키지를 설치하면 됩니다.

| 실행 위치 | JDK 기준 | CPU architecture | 판단 |
| --- | --- | --- | --- |
| macOS Apple Silicon | Oracle OpenJDK 25 또는 Temurin 25 | `aarch64`/`arm64` | 정상 |
| Windows Intel/AMD | Oracle OpenJDK 25 또는 Temurin 25 | `x86_64`/`amd64` | 정상 |
| GitHub Actions | Eclipse Temurin 25 | Linux `x86_64` | CI 기준 |
| Docker build/runtime | Eclipse Temurin 25 | host에 맞는 multi-arch image | 컨테이너 기준 |

`aarch64`, `arm64`, `x86_64`, `amd64`는 Java 버전이 아니라 CPU architecture입니다.
각 운영체제에 맞는 설치 파일만 고르면, 소스와 Java 25 class file은 동일하게
공유할 수 있습니다.

```bash
java -version
```

출력의 major가 `25`인지 확인합니다. 저장소는 다음 세 곳에서 25를 고정합니다.

- `.java-version`: CI와 version manager가 읽는 팀 기준
- `build.gradle.kts`의 Java toolchain: compile/test/application용 JDK 기준
- `gradle/gradle-daemon-jvm.properties`: Gradle 자체를 실행하는 Daemon JVM 기준

macOS에서 설치된 JDK 목록은 다음과 같이 확인할 수 있습니다.

```bash
/usr/libexec/java_home -V
/usr/libexec/java_home -v 25
uname -m
```

현재 장비에서는 JDK 이름 `openjdk-25`, vendor `Oracle Corporation`, architecture
`arm64`로 인식되는 것이 정상입니다. Windows PowerShell에서는 다음을 확인합니다.

```powershell
java -version
$env:PROCESSOR_ARCHITECTURE
where.exe java
```

Windows 팀원과 macOS 팀원이 같은 JDK 설치 파일이나 절대 경로를 공유하면 안 됩니다.
각자 OS/CPU에 맞는 JDK를 설치하고, 프로젝트에서는 major 25만 맞춥니다.

### 3.2 Docker Desktop

Docker Engine과 `docker compose` 명령이 모두 필요합니다. Spring Boot의 Compose
연동에 필요한 최소 Compose 버전은 2.2.0이며, 가능하면 Docker Desktop 최신
안정판을 사용합니다.

```bash
docker --version
docker compose version
docker info
```

`docker info`가 daemon 연결 오류를 내면 Docker Desktop을 먼저 실행합니다.

### 3.3 Gradle

Gradle을 시스템에 별도로 설치하지 않습니다. 항상 저장소의 Wrapper를 사용합니다.

```bash
./gradlew --version
```

Windows PowerShell에서는 다음 명령을 사용합니다.

```powershell
.\gradlew.bat --version
```

출력에서 다음을 확인합니다.

- `gradle/wrapper/gradle-wrapper.properties`에 고정된 Gradle 버전
- `Daemon JVM` 또는 JVM criteria가 Java 25
- OS와 architecture가 현재 장비와 일치

`Launcher JVM`은 wrapper를 시작한 shell의 Java이고, `Daemon JVM`은 실제 Gradle
build를 실행하는 Java입니다. shell 기본 Java가 26이어도 저장소의 Daemon criteria와
Java toolchain이 25를 선택하지만, 혼동을 줄이려면 IntelliJ Gradle JVM과 터미널의
`JAVA_HOME`도 25로 맞추는 것을 권장합니다. `org.gradle.java.home`에 개인별 절대
경로를 커밋하지 않습니다. Windows와 macOS에서 경로가 서로 다르기 때문입니다.

### 3.4 음성 검증 도구

로컬 실행과 테스트에는 FFmpeg 6 이상 및 해당 배포판의 ffprobe가 필요합니다.
Windows에서는 [FFmpeg 다운로드 안내](https://ffmpeg.org/download.html)의 빌드를 풀고
`bin`을 터미널·IDE의 PATH에 추가합니다. Ubuntu에서는 `sudo apt-get install ffmpeg`,
macOS에서는 `brew install ffmpeg`를 사용할 수 있습니다.
`ffmpeg -version`과 `ffprobe -version`으로 설치를 확인합니다.
CI와 Docker 런타임은 배포판의 FFmpeg 패키지를 설치합니다.
애플리케이션은 시작할 때 각 명령의 버전 출력 첫 줄에서 `ffmpeg`와 `ffprobe`를 확인하고 임시 파일을 생성·삭제합니다.
실행 파일이 없거나 지정한 경로가 다른 도구를 실행하면 `PROCESS_UNAVAILABLE`로 기동이 실패합니다.

| 설정 | 기본값 | 용도 |
| --- | --- | --- |
| `VOICE_FFMPEG`, `VOICE_FFPROBE` | `ffmpeg`, `ffprobe` | PATH에서 찾는 실행 파일명 또는 신뢰할 수 있는 절대 경로 |
| `VOICE_TEMP_DIRECTORY` | JVM 임시 디렉터리 | 실행 계정이 읽고 쓸 수 있는 디렉터리. Compose에서는 64 MiB tmpfs |
| `SPRING_SERVLET_MULTIPART_LOCATION` | 서블릿 컨테이너 임시 디렉터리 | multipart 원본 저장 위치. 지정할 때는 실행 계정이 쓸 수 있는 디렉터리를 준비합니다. Compose에서는 디코더 사본과 같은 tmpfs를 사용합니다. |
| `VOICE_VALIDATION_TIMEOUT` | `5s` | probe와 decode를 합한 실행 시간. 0초 초과 60초 이하 |
| `VOICE_VALIDATION_MAX_CONCURRENT` | `2` | 업로드 원본 보관과 FFmpeg 검증에 각각 적용하는 동시성 한도. 1~32, 포화 시 대기열 없이 실패 |

로컬과 CI는 프로세스 동시성, 실행 시간, 스레드 수, 단일 메모리 할당 및 출력 크기를 제한합니다.
디코더의 `framecrc` 표준 출력은 검증된 Opus 트랙 수에 4 MiB를 곱한 크기까지 줄 단위로 읽습니다.
표준 오류와 ffprobe 출력은 각각 4 MiB로 제한합니다. 모든 트랙에 같은 실행 기한과 30초 음성 길이 한도를 적용합니다.
FFmpeg의 SeekHead 위치 계산에 영향을 주는 Segment 바깥의 Void는 검증용 사본에서만 제외합니다.
Compose의 app 서비스는 CPU 2개, 메모리 1536 MiB, PID 384개로 제한합니다. 서블릿 multipart 원본과 디코더 사본을
`/tmp/voice-validation`의 64 MiB tmpfs에 저장하며 동시성은 2로 설정합니다. 파일 10 MiB와 multipart 요청
전체 11 MiB 한도에서 요청당 최대 21 MiB, 2건에 42 MiB를 보수적으로 산정합니다.
동시성을 높일 때는 `compose.yaml`의 동시성 설정과 tmpfs 용량을 함께 조정하고 파일시스템 여유 공간을 둡니다.
JVM 힙은 원본 배열과 AI 요청의 복사본까지 별도로 산정합니다.

발화 POST는 지연 multipart 파싱을 사용합니다. 업로드 슬롯은 로그인·CSRF 검사가 끝난 뒤 파싱 전에 확보하며,
원본 바이트 사용과 서블릿 파트 정리가 끝나면 반환합니다. 포화 상태에는 기존 공통 `500 INTERNAL_ERROR` 응답을 사용합니다.
같은 키 재전송도 원본을 비교해야 하므로 업로드 슬롯이 필요합니다.

파싱 전 거부에서도 오류 응답을 전달할 수 있도록 Tomcat의 `server.tomcat.max-swallow-size`는
multipart 전체 요청과 같은 11 MiB까지 미처 읽지 않은 본문을 폐기합니다. 느린 업로드의 본문 수신 기한은 배포 환경의 후속 운영 항목입니다.
프로세스 강제 종료나 호스트 장애가 일어나면 일반 디스크의 임시 파일이 남을 수 있으므로, 운영에서는
수명이 제한된 전용 임시 공간을 사용합니다. 5초 실행 한도는 발화 처리 기한 20초와 별개입니다.

실제 바이너리 통합 테스트는 `./gradlew test --tests '*VoiceAudioValidatorIntegrationTests'`로 실행할 수
있습니다. PATH를 쓰지 않는 경우 위의 두 실행 파일 환경 변수를 테스트에도 적용합니다.

SCRUM-87의 HTTP 업로드, PostgreSQL 접수·만료 경합, AI 문맥과 Mock 요청을 함께 검증하려면
Docker 데몬을 시작한 뒤 저장소 루트에서 실행합니다.

```sh
./gradlew test --tests '*VoiceTurnPostTests' --tests '*AiTurn*' --tests '*VoiceAudioValidator*' --tests '*VoiceProcessRunnerTests' --tests '*TurnAcceptanceTests' --tests '*TurnResultTests'
./gradlew clean check
```

Windows PowerShell에서는 `./gradlew`를 `.\gradlew.bat`로 바꿉니다. [Backend CI](../.github/workflows/ci.yml)의 정책·CI 계약·Compose 검사는 Linux 셸에서 재실행합니다. 공개 계약 문서의 정적 검증 명령은 [P0 검증 재실행](p0/README.md#검증-재실행)을 따릅니다. 검증 범위와 후속 Task는 [대화 인계서 §16](CONVERSATION_HANDOFF.md#16-scrum-87-음성-발화-접수와-ai-요청)에 기록합니다.

## 4. 최초 설정

저장소 루트에 `.env`가 없으면 `cp .env.example .env`로 만듭니다. 실행 전에 [§6](#6-환경변수와-비밀값)에 따라
`SUMMARY_PROCESSING_TIMEOUT`과 `TURN_PROCESSING_TIMEOUT`을 양수로 설정합니다.

```bash
./gradlew clean check
./gradlew bootRun
```

API를 호출하기 전에 §6의 이메일 발급·요청 제한 키 파일을 준비합니다. 키가 없으면 health는
기동 확인에 사용할 수 있지만 보호 대상 API는503을 반환합니다. 실제 `.env`는 덮어쓰지 않습니다.

`spring-boot-docker-compose`가 `compose.yaml`을 발견해 PostgreSQL을 시작하고,
연결 정보를 애플리케이션에 제공합니다. 설정은 `start-only`이므로 애플리케이션을
종료해도 PostgreSQL은 계속 실행됩니다.

상태를 확인합니다.

```bash
docker compose ps
curl http://localhost:8080/actuator/health
```

기대 응답은 다음과 같습니다.

```json
{"status":"UP"}
```

작업을 마친 뒤 로컬 컨테이너만 멈출 때는 다음 명령을 사용합니다.

```bash
docker compose stop
```

## 5. IntelliJ IDEA 설정

Java 25 언어 기능은 IntelliJ IDEA 2025.2부터 지원됩니다. 현재 설치된 2025.2.2도
빌드에 사용할 수 있지만, 기준일의 최신 안정판인 2026.2로 업데이트를 권장합니다.
특히 Spring Boot 4 설정 분석과 최신 수정 사항은 새 IDE에서 더 안정적입니다.
업데이트 전에도 Gradle build와 애플리케이션 실행 자체는 가능합니다.

### 5.1 프로젝트 열기

1. IntelliJ에서 **Open**을 선택합니다.
2. 이 저장소의 `backend` 디렉터리를 선택합니다.
3. 프로젝트 신뢰 여부가 표시되면 저장소를 확인한 뒤 **Trust Project**를
   선택합니다.
4. `build.gradle.kts`를 Gradle 프로젝트로 불러옵니다.

### 5.2 JDK와 Gradle JVM

아래 값을 모두 확인합니다. 한 항목만 26으로 남아 있어도 IDE 동기화와 터미널
build가 서로 다른 JVM을 사용할 수 있습니다.

| 위치 | 설정 | 값 |
| --- | --- | --- |
| File → Project Structure → Project | SDK | `openjdk-25` (Oracle OpenJDK 25) |
| File → Project Structure → Project | Language level | `25` 또는 `SDK default (25)`, preview 비활성 |
| File → Project Structure → Modules | Module SDK | `Project SDK` 상속 |
| Settings → Build Tools → Gradle | Distribution | `gradle-wrapper.properties`/Wrapper |
| Settings → Build Tools → Gradle | Gradle JVM | `Project SDK (openjdk-25)` |
| Settings → Build Tools → Gradle | Build and run using | `Gradle` |
| Settings → Build Tools → Gradle | Run tests using | `Gradle` |
| Settings → Compiler → Java Compiler | Target bytecode | `25` |
| Settings → Editor → File Encodings | Global/Project encoding | `UTF-8` |

macOS에서는 **IntelliJ IDEA → Settings** 또는 `⌘,`, Windows에서는 **File →
Settings** 또는 `Ctrl+Alt+S`로 설정을 엽니다. 적용 순서는 다음과 같습니다.

1. **File → Project Structure → SDKs**에서 `openjdk-25`의 Home path가 실제 JDK
   25 경로인지 확인합니다. macOS 현재 기준은
   `~/Library/Java/JavaVirtualMachines/openjdk-25/Contents/Home`입니다.
2. **Project**와 **Modules**에서 위 표의 SDK와 Language level을 적용합니다.
3. Gradle 설정에서 JVM을 `Project SDK`로 선택합니다. 시스템 기본 JDK나
   `JAVA_HOME` 자동 선택에 맡기지 않습니다.
4. Wrapper, Gradle build, Gradle test runner를 선택하고 **Apply**합니다.
5. Gradle 도구 창의 **Reload All Gradle Projects**를 실행합니다.
6. IntelliJ Terminal에서 `./gradlew --version`(Windows는
   `.\gradlew.bat --version`)과 `./gradlew javaToolchains`를 실행합니다.

IntelliJ 자체를 실행하는 JetBrains Runtime(JBR)은 Project SDK가 아닙니다.
**Help → Find Action → Choose Boot Java Runtime for the IDE**에서 JBR을 Oracle JDK로
바꾸지 않습니다. 변경해야 하는 것은 Project SDK, Module SDK, Gradle JVM,
Run Configuration JRE입니다.

`.idea/`는 개인 경로와 UI 상태를 포함하므로 Git에서 제외됩니다. 대신 커밋된
Java toolchain과 `gradle-daemon-jvm.properties`가 모든 팀원의 Gradle Daemon을
vendor와 OS에 관계없이 Java 25로 제한합니다.

### 5.3 실행 구성

Spring Boot 실행 구성을 만들 때 다음 값을 사용합니다.

| 설정 | 값 |
| --- | --- |
| Main class | `com.dodamdodam.backend.DodamDodamBackendApplication` |
| Use classpath of module | `dodamdodam-backend.main` 또는 IntelliJ가 생성한 main module |
| Working directory | 저장소의 `backend` 루트 |
| JRE | Project SDK 25 |

`.env`는 `application.yml`의 optional config import로 로드됩니다. 따라서 실제
OAuth 값은 Run Configuration에 중복 입력하지 않아도 됩니다. Working directory가
저장소 루트가 아니면 `.env`를 찾지 못하므로 반드시 위 값을 확인합니다.

애플리케이션 실행 버튼이 여러 개 보이면 Spring Boot main class 실행 구성 또는
Gradle의 `bootRun` 중 하나를 사용합니다. 둘 다 JDK 25여야 하며 동시에 실행해서
8080 port를 중복 점유하지 않습니다.

### 5.4 Docker와 IntelliJ의 관계

`Dockerfile`의 `eclipse-temurin:25-jdk`/`eclipse-temurin:25-jre`에서 Eclipse는
**Eclipse Temurin이라는 JDK 배포판 이름**입니다. Eclipse IDE를 사용한다는 뜻이
아니므로 IntelliJ와 충돌하지 않습니다.

Docker Desktop과 `docker compose` CLI만으로 모든 개발 명령을 실행할 수 있습니다.
IntelliJ의 Docker plugin은 Containers/log/image를 IDE 안에서 보고 싶을 때만
사용하는 선택 기능입니다. 연결한다면 **Settings → Build, Execution, Deployment →
Docker**에서 Docker Desktop socket 연결이 성공하는지만 확인합니다.

Compose와 Temurin image는 multi-architecture를 지원하므로 Apple Silicon에서는
ARM64 image, 일반 Windows PC에서는 AMD64 image가 자동 선택됩니다. `compose.yaml`에
`platform: linux/amd64`를 고정하지 않습니다. PostgreSQL raw volume을 Mac과 Windows
사이에 복사하지 말고 데이터 이동이 필요하면 `pg_dump`/`pg_restore`를 사용합니다.

### 5.5 IDE 캐시 문제

Gradle reload 뒤 `.idea/workspace.xml`의 오래된 Kotlin DSL cache에 Corretto 26 경로가
남아 보이거나 `.idea/compiler.xml`에 `-parameters`가 중복되어 보이면 IDE가 아직
이전 Gradle model을 저장한 상태입니다. IDE를 한 번 재시작하고 Gradle project를
reload합니다. 그래도 26이 사용되면 Gradle JVM을 다시 `Project SDK`로 선택하고
`./gradlew --stop` 후 reload합니다. `.idea/workspace.xml`과 `compiler.xml`은 개인별
cache이므로 팀 문서나 commit에 포함하지 않습니다.

## 6. 환경변수와 비밀값

### 이메일 발급과 전역 요청 제한 키

SCRUM-77은 `AUTH_RATE_LIMIT_KEY_FILE`, `EMAIL_CODE_KEY_FILE`의 **서로 다른 raw 32바이트 파일**을
사용합니다. 파일은 프로세스 시작 시 읽으므로 변경 뒤 모든 인스턴스를 재시작합니다. 키가 없거나 길이가
틀리면 해당 보안 처리를 503으로 거부하며 상수 키로 대체하지 않습니다. 제한 키 누락은 API/OAuth 진입을
거부하지만 health/static에는 적용하지 않습니다. 번호 키·SMTP 설정만 빠진 경우 다른 API는 유지합니다.

개발자가 로컬에서 직접 준비하는 예시입니다. 아래 명령은 키 내용을 출력하지 않습니다.

```bash
mkdir -p .secrets
chmod 700 .secrets
umask 077
openssl rand -out .secrets/rate-limit.key 32
openssl rand -out .secrets/email-code.key 32
```

`.secrets/`는 Git·Docker build에서 제외하며 full Compose는 `/run/secrets`에 읽기 전용으로
마운트합니다. 로컬 macOS/Linux/WSL에서는 `./scripts/compose-local.sh up --build`를 사용합니다.
이 스크립트는 호스트 파일 소유자와 같은 **비루트 UID/GID**로 앱을 실행하므로 디렉터리0700·파일0600을
그대로 유지합니다. root 실행을 거부하며 비밀 파일을 다른 사용자에게 공개하거나 소유권을 바꾸지 않습니다.
이미지·일반 Compose의 기본 사용자는 기존10001:10001이며 별도 배포에서는 이 UID/GID에만
읽기 권한이 있는 비밀 파일 전달 방식을 준비합니다. 앱은 파일을 읽기만 하므로 다른 로컬 UID도 이미지의
공개 jar를 읽어 실행할 수 있습니다. `.env.example`의 파일 경로는 bootRun 기준이며 Compose 내부 경로는 별도 지정됩니다.
SMTP 인증 비밀번호는 `SMTP_PASSWORD_FILE`의 UTF-8 파일에 줄바꿈 없이 보관합니다. 파일 내용을
대화·로그·PR에 붙이지 않습니다. 운영에서는 동일 환경의 모든 인스턴스에 같은 키를 안전하게 배포합니다.

`SMTP_HOST`, `SMTP_PORT`(기본587), `SMTP_FROM`, `SMTP_USERNAME`, `SMTP_PASSWORD_FILE`을
설정합니다. 기본은 STARTTLS 필수이며 implicit TLS는 `SMTP_SSL=true`, `SMTP_STARTTLS=false`로
구성합니다. 서버 인증서·호스트 이름 검사를 유지합니다. 평문은 인증 없는 loopback 테스트 서버에만
허용합니다. 연결·읽기·쓰기 timeout은 모두 `SMTP_TIMEOUT_MS`(기술 기준5000ms, 양의 int)입니다.
설정 오류·발송 거부·timeout·결과 불명확은 해당 challenge를 별도 Tx에서 폐기한 뒤503으로 처리합니다.

키 교체는 발급/검증/소비를 중단하고 진행 중 작업을 마친 유지보수 시간에 수행합니다. 번호 키를 바꾸기
전에 기존 미소비·미폐기 challenge를 폐기하며 소비 완료 행·세션·제한 예산을 초기화하지 않습니다.
제한 키 교체로 활성 예산이 초기화되므로 활성 window/차단이 모두 끝난 것을 DB에서 확인한 뒤 교체합니다.
자동 키 회전·초기화 API는 제공하지 않습니다. 로컬 SMTP 테스트 통과는 운영 수신함 도달률 검증과 다릅니다.


`.env.example`을 `.env`로 복사하고 로컬 값만 수정합니다. `.env`와 `.env.*`는
Git에서 제외되며 `.env.example`만 커밋됩니다.

| 변수 | 기본값/예시 | 용도 |
| --- | --- | --- |
| `POSTGRES_DB` | `dodamdodam` | 로컬 DB 이름 |
| `POSTGRES_USER` | `dodamdodam` | 로컬 DB 사용자 |
| `POSTGRES_PASSWORD` | `dodamdodam_local` | 로컬 전용 DB 비밀번호 |
| `POSTGRES_PORT` | `5432` | 호스트 공개 포트 |
| `SERVER_PORT` | `8080` | Spring Boot 포트 |
| `GOOGLE_CLIENT_ID` | 발급 값 | Google Web OAuth client ID |
| `GOOGLE_CLIENT_SECRET` | 발급 값 | Google OAuth secret |
| `KAKAO_CLIENT_ID` | REST API key | Kakao OIDC client ID |
| `KAKAO_CLIENT_SECRET` | 발급 값 | 활성화한 Kakao client secret |
| `APP_CORS_ALLOWED_ORIGINS` | `http://localhost:3000,http://localhost:5173` | React 개발 origin 목록 |
| `APP_LOGIN_SUCCESS_URL` | `http://localhost:5173/oauth/callback` | 로그인 성공 후 React 이동 주소 |
| `SESSION_COOKIE_SECURE` | `false` | 로컬 HTTP에서는 false, HTTPS 환경에서는 true |
| `SESSION_COOKIE_SAME_SITE` | `lax` | 세션·CSRF 쿠키의 SameSite. `none`은 Secure=true 필요 |
| `SUMMARY_PROCESSING_TIMEOUT` | 기본값 없음, 명시적 Duration 필수 | 요약 접수부터의 처리 기한. 양수·마이크로초 정밀도이며 D13/D14 수치는 별도 확정 |
| `TURN_PROCESSING_TIMEOUT` | 기본값 없음, 명시적 Duration 필수 | 신규 발화 접수부터의 원래 처리 기한. 양수·마이크로초 정밀도이며 재전송 시 연장하지 않음 |

`SUMMARY_PROCESSING_TIMEOUT`과 `TURN_PROCESSING_TIMEOUT`은 운영 기본값을 두지 않는다. `.env.example`의 빈 값을
확정한 양의 Duration으로 채우거나 실행 환경에서 명시해야 하며, 미설정·0·음수는 기동 오류다.
기존 개인 `.env`는 자동으로 수정하지 않는다. 테스트의 `src/test/resources/application.properties`에
지정한 60초는 합성 fixture용 값이며 운영 정책을 확정한 값이 아니다.
발화 기한의 Spring 설정 경로는 `app.conversation.turn.processing-timeout`이며 요약 설정 접두어와 구분한다.
SCRUM-87의 P0 발화 POST 검증에는 `TURN_PROCESSING_TIMEOUT=20s`를 명시한다.

세션 쿠키 `JSESSIONID`는 HttpOnly이며, `XSRF-TOKEN`은 기존 FE 호환을 위해
HttpOnly=false를 유지합니다. 두 쿠키 모두 Path=/, Domain 미설정(host-only)으로
발급하고 Secure·SameSite 설정을 공유합니다. FE가 JSON 응답의 토큰만 사용한다면
CSRF 쿠키의 HttpOnly=true 전환을 별도로 검토할 수 있습니다.

로컬 HTTP는 `SESSION_COOKIE_SECURE=false`, `SESSION_COOKIE_SAME_SITE=lax`를
사용합니다. HTTPS 환경은 Secure=true로 설정하고, FE/API가 같은 사이트인지에 따라
SameSite를 결정합니다. `none`과 Secure=false의 조합은 기동 시 거부합니다.
Google 로그인은 외부 사이트에서 GET callback으로 돌아오므로 `strict`를 권장하지
않습니다. 실제 운영 origin·SameSite와 브라우저 쿠키 전달은 D17 확정 후 검증하며,
테스트의 Secure=true·None 조합은 운영 설정을 확정한 것이 아닙니다.

`application.yml`의 `local-...` OAuth 값은 자격 증명이 없을 때도 context가
기동되도록 만든 비밀이 아닌 placeholder입니다. 실제 공급자 로그인에는 사용할 수
없습니다.

비밀이 노출되었다면 Git 기록만 지우는 것으로 끝내지 말고 해당 공급자 콘솔에서
즉시 폐기하고 재발급합니다.

## 7. PostgreSQL과 Flyway

### 7.1 컨테이너만 직접 실행

애플리케이션과 별도로 DB를 관리하려면 다음 명령을 사용합니다.

```bash
docker compose up -d postgres
docker compose logs -f postgres
```

IntelliJ Database 도구 연결 값은 다음과 같습니다.

| 항목 | 값 |
| --- | --- |
| Host | `localhost` |
| Port | `.env`의 `POSTGRES_PORT` (`5432`) |
| Database | `.env`의 `POSTGRES_DB` (`dodamdodam`) |
| User | `.env`의 `POSTGRES_USER` (`dodamdodam`) |
| Password | `.env`의 `POSTGRES_PASSWORD` |

CLI로 접속할 수도 있습니다.

```bash
docker compose exec postgres psql -U dodamdodam -d dodamdodam
```

### 7.2 PostgreSQL 18 볼륨 주의사항

PostgreSQL 공식 Docker 이미지는 18부터 기본 `PGDATA`와 volume 기준 경로가
바뀌었습니다. 이 저장소는 의도적으로 다음 경로를 사용합니다.

```yaml
volumes:
  - postgres-data:/var/lib/postgresql
```

예전 예제의 `/var/lib/postgresql/data`로 바꾸지 않습니다. major 업그레이드는
이미지 태그만 변경하는 작업이 아니며, 백업과 `pg_upgrade` 또는 dump/restore
계획이 필요합니다.

### 7.3 마이그레이션 규칙

프레임워크 세션은 Spring Session JDBC로 PostgreSQL에 저장합니다.
`V1__create_spring_session_tables.sql`은 실제 사용 버전 4.1.1의 공식 PostgreSQL
스키마를 적용하며, `SPRING_SESSION`과 `SPRING_SESSION_ATTRIBUTES`를 생성합니다.
`spring.session.jdbc.initialize-schema=never`로 프레임워크의 자동 스키마 생성을
끄고 Flyway만 스키마를 관리합니다.

`spring.session.jdbc.flush-mode=immediate`는 세션 변경을 즉시 DB에 기록합니다.
이 저장은 업무 DB 트랜잭션과 자동으로 원자적이지 않습니다. 현재 기본 timeout은
30분이고 쿠키 이름은 `JSESSIONID`입니다. 공유 로그인 전략을 거친 일반 세션만
inactive interval=-1과 업무 expires_at=NULL로 전환합니다.

일반 인증 세션은 로그인 성공 시와 보호 API의 유효한 사용 후 `JSESSIONID`를
`Max-Age=31536000`(365일)로 발급·갱신합니다. `SessionCookieRenewalFilter`는 Spring Session의
native 저장 뒤 실제 응답 커밋 전에 저장된 principal·계정·문맥과 DB의 현재 유효성을
다시 확인합니다. 기존 `CookieSerializer`를 재사용하므로 인코딩·Path·Domain·HttpOnly·
Secure·SameSite 설정이 일치하며, 같은 응답에 세션 쿠키를 중복 발급하지 않습니다.
응답 전 상태가 무효해지면 성공 본문을 제거하고 401, 저장소 장애는 503을 반환합니다.
이때 요청 ID·보안·CORS 헤더는 유지합니다.

익명/OAuth 임시 세션과 공개 CSRF 조회에는 지속 쿠키를 적용하지 않습니다.
실패 응답은 갱신하지 않으며 로그아웃의 `Max-Age=0` 만료가 갱신보다 우선합니다.
쿠키 사용은 `securityContextId`·`setup_generation`·보호자 확인 1800초·PIN 버전이나
두 PIN 목적 proof의 만료를 변경하지 않습니다. 공개 엔드포인트가 나중에 인증 권한을
사용한다면 동일한 공통 인증 판정을 호출해야 갱신 대상이 됩니다.

현재 Spring Session JDBC 4.1.1의 기본 명시적 삭제 SQL은 음수 timeout을 제외합니다.
`SessionConfig.explicitSessionDeletion`은 표준 `SessionRepositoryCustomizer`로
`deleteById`를 ID 기준 삭제로 설정하여 무기한 세션도 로그아웃·교체·보상 때 삭제합니다.
Flyway 스키마와 만료 cleanup은 표준 구현을 유지합니다. 근거는
[4.1.1 저장소 소스의 DELETE_SESSION_QUERY](https://github.com/spring-projects/spring-session/blob/4.1.1/spring-session-jdbc/src/main/java/org/springframework/session/jdbc/JdbcIndexedSessionRepository.java)이며,
유한·무기한 세션의 명시적 삭제와 속성 cascade를 실제 PostgreSQL 테스트로 검증합니다.

업무 계정과 보안 문맥은 V2의 `accounts`·`session_security`, PIN challenge/token은
V3의 `email_verifications`에 저장합니다. `session_security.expires_at=NULL`을
허용하며 guardian 기한·PIN 버전은 함께 설정하거나 함께 해제해야 합니다.
`SessionSecurityRepository.revokeCurrentContext(accountId, securityContextId)`는
현재 문맥·guardian·미소비 두 PIN 목적을 한 업무 트랜잭션에서 폐기합니다.
무효 문맥은 false, DB 실패는 예외로 전달합니다. 프레임워크 세션·쿠키 정리는
이 업무 트랜잭션의 커밋을 확인한 뒤 실행하며, API 로그아웃이 이 순서를 사용합니다.

보호 API는 `AuthenticatedSessionService.requireAuthenticatedSession(request)`를
통해 프레임워크 세션·인증 principal·업무 문맥을 함께 확인합니다. principal 이름은
계정 UUID 문자열이고, native 세션의 `accountId`·`securityContextId` 속성은 UUID입니다.
계정/문맥 결합, 폐기, 최신 계정 버전과 DB 현재 시각 기준의 유한 만료를 매번 검사하며
일반 세션의 NULL 기한도 다른 검사를 생략하지 않습니다. 유효하면 두 UUID를 반환합니다.
무효/비로그인은 `401 AUTHENTICATION_REQUIRED`, 저장소 읽기·쓰기·역직렬화 실패는
`503 AUTH_STATE_UNAVAILABLE` 공통 JSON으로 처리합니다. CSRF 실패의 403은 인증 판정보다
먼저 처리하고, API 인증 실패에 로그인 페이지 redirect나 익명 요청 저장용 세션을 만들지 않습니다.
Backend 컨트롤러의 명시적 인증 저장소 장애는 `503 AUTH_STATE_UNAVAILABLE`, 그 밖의
미처리 업무 오류는 원문 없는 `500 INTERNAL_ERROR`로 변환합니다. JSON·UUID 구조 오류는
400이며 자녀 기능의 404·409 처리가 공통 fallback보다 우선합니다. 진행 중 로그인 실패는
외곽 필터로 전달해 보상 폐기하며, MVC 밖의 Spring Session 저장 장애도 기존 503 경로를 유지합니다.

로그인 소비자는 **자격 검증 트랜잭션을 마친 뒤** 공유
`SessionAuthenticationStrategy.onAuthentication(authentication, request, response)`를 호출하고,
인증 결과를 `SecurityContextHolder`에 설정한 다음 동일한
`SecurityContextRepository.saveContext(context, request, response)`로 명시적으로 저장합니다.
principal 이름은 인증이 끝난 계정 UUID 문자열이어야 합니다. 실제 비밀번호 검증과
provider sub→계정 UUID 매핑은 SCRUM-78·93의 책임이며, 이번 테스트의 수동 로그인 API와
synthetic OAuth 결과는 테스트 구성에서만 제공합니다.

공유 `LoginSessionAuthenticationStrategy`는 기존 계정·문맥의 자격 폐기와 새 문맥 등록을
별도 업무 트랜잭션에서 커밋한 뒤 표준 세션 고정 방지·CSRF 교체를 각각 한 번 수행합니다.
기존 일반 속성·guardian 값은 새 native 세션에 복사하지 않으며, 새 업무 문맥의 guardian은
비어 있고 setup_generation은 0입니다. 계정 간 교체는 계정 UUID 정렬 순서로 잠급니다.
이메일 소비자는 업무 DB 잠금을 유지한 상태로 이 전략을 호출하지 않아야 합니다.

`LoginSecurityContextRepository`는 표준 request/native 저장소에 인증을 저장한 뒤
native 세션을 재조회합니다. 저장된 principal·accountId·securityContextId와 음수 timeout,
업무 문맥의 최신 계정 버전·미폐기·만료 상태를 확인합니다. 저장 호출의 정상 반환만으로
성공으로 판단하지 않으며, `AuthStateErrorFilter`가 native 응답 저장 뒤 HTTP 응답 직전에도
같은 판정을 수행합니다. 명시적 saveContext를 빠뜨린 소비자도 성공 응답을 낼 수 없습니다.

새 문맥 커밋 후 저장 실패·누락·재판정 실패는 새 문맥을 보상 폐기하고 native 세션 삭제를
시도한 뒤 `503 AUTH_STATE_UNAVAILABLE`로 처리합니다. 이전 폐기 문맥·guardian은 복구하지
않으며, 응답을 커밋하기 전 새 JSESSIONID와 성공 Location을 제거합니다. 보상 DB 확인도
실패하면 성공으로 간주하지 않고 503을 유지합니다. 이 경우 DB 정리 완료를 보장할 수 없으며
별도 보상 큐는 두지 않습니다. 이미 전송한 응답 바이트는 재작성할 수 없습니다.

새 스키마 파일은 다음 위치와 이름 규칙을 사용합니다.

```text
src/main/resources/db/migration/V1__create_member_table.sql
src/main/resources/db/migration/V2__add_member_profile.sql
```

- 적용된 migration 파일은 수정하지 않습니다.
- 변경은 항상 다음 version의 새 migration으로 추가합니다.
- 애플리케이션의 `ddl-auto`는 `validate`를 유지합니다.
- migration과 관련 repository 통합 테스트를 같은 PR에 포함합니다.
- PostgreSQL 전용 SQL을 사용했다면 그 의도를 migration 주석이나 PR에 남깁니다.

로컬 데이터를 완전히 버리고 초기화해야 할 때만 다음 명령을 사용합니다.

```bash
docker compose down --volumes
```

이 명령은 `dodamdodam-backend` Compose 프로젝트의 로컬 PostgreSQL 데이터를
복구할 수 없게 삭제합니다. 필요한 데이터가 없는지 먼저 확인합니다.

DB 비밀번호를 `.env`에서 바꿔도 이미 생성된 volume의 기존 계정 비밀번호는
자동으로 바뀌지 않습니다. 로컬 초기화가 가능한 경우 volume을 재생성하거나,
필요한 데이터가 있으면 SQL로 비밀번호를 변경합니다.

## 8. Google 로그인 설정

이 서비스는 브라우저가 Backend의 로그인 URL로 이동하는 서버 측 Authorization
Code 흐름을 사용합니다.

1. Google Cloud Console에서 프로젝트를 선택하거나 생성합니다.
2. OAuth 동의 화면을 구성하고 필요한 테스트 사용자를 등록합니다.
3. OAuth client 유형을 **Web application**으로 생성합니다.
4. Authorized redirect URI에 다음 값을 정확히 등록합니다.

```text
http://localhost:8080/login/oauth2/code/google
```

5. client ID와 secret을 `.env`의 `GOOGLE_CLIENT_ID`,
   `GOOGLE_CLIENT_SECRET`에 넣습니다.

로그인 시작 URL:

```text
http://localhost:8080/oauth2/authorization/google
```

scheme, host, port, path, trailing slash 중 하나라도 콘솔 값과 다르면
`redirect_uri_mismatch`가 발생합니다.

## 9. Kakao 로그인 설정

기존 OAuth 기반 코드의 선택적 구성 참고입니다. [현재 P0 정책](p0/Decision_Record.md)에 따라 Kakao는 P0 구현·인수 범위에서 제외하며, P0 개발에 실제 Kakao 자격 증명 발급을 요구하지 않습니다.

1. Kakao Developers에서 애플리케이션을 생성합니다.
2. **Kakao Login**을 활성화합니다.
3. **OpenID Connect**를 활성화합니다.
4. Redirect URI에 다음 값을 등록합니다.

```text
http://localhost:8080/login/oauth2/code/kakao
```

5. 앱의 **REST API key**를 `.env`의 `KAKAO_CLIENT_ID`에 넣습니다.
6. Client Secret을 활성화하고 발급 값을 `KAKAO_CLIENT_SECRET`에 넣습니다.
7. 동의 항목에서 닉네임과 이메일 정책을 팀 정책에 맞게 설정합니다.

로그인 시작 URL:

```text
http://localhost:8080/oauth2/authorization/kakao
```

Kakao 이메일은 계정 상태와 동의 정책에 따라 없을 수 있습니다. 사용자 식별자는
이메일 단독이 아니라 `provider + sub` 조합을 기준으로 설계합니다.

Kakao endpoint, JWK endpoint, issuer는 공식 Discovery 문서의 값으로 코드에
명시했습니다. 이 방식은 시작할 때 Discovery 서버에 의존하지 않으면서도 ID token의
서명과 issuer 검증 정보를 유지합니다.

## 10. React 연동 기준

### 10.1 OAuth 진입과 cookie 전달

로그인 버튼은 AJAX로 공급자 URL을 호출하기보다 브라우저 navigation을 사용합니다.

```text
GET http://localhost:8080/oauth2/authorization/google
GET http://localhost:8080/oauth2/authorization/kakao
```

로그인 후 Backend는 `APP_LOGIN_SUCCESS_URL`로 이동합니다. React가 세션 기반 API를
호출할 때는 cookie 전달을 켭니다.

```javascript
await fetch("http://localhost:8080/api/v1/example", {
  credentials: "include",
});
```

React 개발 서버가 다른 port를 사용하면 `APP_CORS_ALLOWED_ORIGINS`와 로그인 성공
URL을 함께 수정합니다. credential을 사용하는 CORS에서는 `*` origin을 사용하지
않습니다. SameSite·Secure는 [환경변수와 비밀값](#6-환경변수와-비밀값)의 쿠키 설정과
배포 구성을 함께 확인합니다.

### 10.2 CSRF 획득과 재획득 시점

POST·PUT·PATCH·DELETE 전에 CSRF 토큰을 확보합니다. 로그인 전 공개 인증 POST도
`XSRF-TOKEN` 쿠키와 `X-XSRF-TOKEN` 헤더가 필요합니다. 쿠키는 브라우저가 관리하고,
FE는 GET `/api/v1/auth/csrf`의 JSON token을 메모리에 보관해 헤더로 전달합니다.
CSRF 응답은 `{headerName, parameterName, token}`이며 `data`로 감싸지 않습니다.
응답의 `parameterName`은 `_csrf`로 유지하지만 query/form 파라미터로 헤더를
대체할 수 없습니다. 토큰 누락·빈 값·불일치는 `403 CSRF_INVALID` JSON 오류로
반환하며, `error.requestId`는 서버 생성 `X-Request-ID`와 같습니다.
응답에는 `Cache-Control: no-store`를 적용합니다.

| 시점 | FE 처리 |
| --- | --- |
| 최초 진입 | credentials를 포함한 GET으로 token을 받은 뒤 공개 인증 POST를 허용합니다. |
| 로그인 성공 | 이전 메모리 token을 비우고 GET을 완료한 뒤 다음 POST를 허용합니다. OAuth는 성공 URL로 돌아온 화면에서 수행하고, 후속 이메일 로그인은 성공 응답 뒤 수행합니다. |
| 로그아웃 성공 | 로그인 상태·이전 메모리 token을 비우고 익명 상태에서 GET을 완료합니다. 후속 API 로그아웃의 204 응답 뒤 수행합니다. |
| 인증 실패 | 성공 시 정리를 적용하지 않습니다. 단, `CSRF_INVALID`이면 아래 복구 절차를 따릅니다. |
| 일반 API 호출 | 현재 token을 재사용합니다. 반복 GET은 기존 쿠키의 같은 token을 반환하므로 매 POST 전에 GET을 반복하거나 강제 회전을 기대하지 않습니다. |

로그인·로그아웃 성공 응답의 쿠키 만료를 적용한 뒤에는 이전 메모리 token을 보내지
않습니다. GET이 실패하면 token을 사용 가능한 상태로 되돌리지 않고 POST를 보류합니다.
FE의 token은 메모리에만 보관하며 token·쿠키 값·raw session ID는 로그에 기록하지
않습니다. 현재 `CookieCsrfTokenRepository`에는 서버 측 폐기 목록이 없으므로 이전
쿠키와 동일 헤더를 수동 재전송하는 것까지 차단한다고 해석하지 않습니다.

### 10.3 호출 예시

다음은 호출 순서 예시입니다. `/api/v1/example`은 설명용 경로이므로 실제 사용할 API로
교체합니다. `refreshCsrf()`는 최초 진입과 로그인·로그아웃 성공 뒤에 호출합니다.

```javascript
let csrf = null;

async function refreshCsrf() {
  csrf = null;
  const response = await fetch("http://localhost:8080/api/v1/auth/csrf", {
    credentials: "include",
    cache: "no-store",
  });
  if (!response.ok) {
    throw new Error(`CSRF 획득 실패: HTTP ${response.status}`);
  }
  const payload = await response.json();
  if (payload?.headerName !== "X-XSRF-TOKEN"
      || typeof payload.token !== "string" || payload.token.length === 0) {
    throw new Error("CSRF 응답 형식 오류");
  }
  csrf = payload;
}

await refreshCsrf();
await fetch("http://localhost:8080/api/v1/example", {
  method: "POST",
  credentials: "include",
  headers: {
    "Content-Type": "application/json",
    [csrf.headerName]: csrf.token,
  },
  body: JSON.stringify({}),
});
```

### 10.4 오류 복구와 재시도

- `403 CSRF_INVALID`: 메모리 token을 비우고 credentials를 포함한 GET으로 다시 받습니다.
  403 응답도 새 CSRF 쿠키를 발급할 수 있으므로 브라우저가 해당 쿠키를 반영하도록 합니다.
  재획득이 성공해도 실패한 업무 POST를 자동 재실행하지 않습니다. 사용자 확인과 해당
  API의 재시도 계약에 따라 별도로 실행합니다.
- `401 AUTHENTICATION_REQUIRED`: 로컬 로그인 상태·token을 비우고 재로그인 흐름으로
  이동합니다. 이메일 로그인 자체의 `401 LOGIN_FAILED`는 자격 증명 실패이므로 구분합니다.
- 네트워크 오류: 서버에서 POST가 처리됐는지 응답 없이 단정할 수 없습니다. 무조건
  재전송하지 않고 조회로 결과를 확인하거나 해당 API의 복구 계약을 따릅니다.
- GET 재획득 실패: 후속 POST를 보류합니다. `429`이면 `Retry-After`만큼 기다리고,
  반복 호출로 토큰을 얻으려 하지 않습니다.

공통 오류·재시도 기준은 [공통 HTTP와 세션 계약](p0/api/01-common.md#section-3)을 따릅니다.

### 10.5 Backend 인증 API 연결

현재 OAuth 로그인은 Spring Security 인증 필터의 공유 세션 전략과 인증 문맥 저장 처리를
사용합니다. 로그아웃은 `POST /api/v1/auth/logout`이며 성공 시 본문 없는 204를 반환합니다.
기본 `/logout` 매핑과 성공 redirect는 제거했습니다. `APP_LOGOUT_SUCCESS_URL` 설정은
더 이상 사용하지 않으며, 204를 받은 FE가 화면 이동과 로컬 상태 정리를 담당합니다.
허용된 origin의 FE는 `/api/**`의 credentialed CORS로 호출할 수 있습니다.
이메일 로그인 자격 검증 API는 SCRUM-78에서 연결합니다.

후속 **이메일 로그인**은 다음 순서를 지킵니다.

1. 자격 증명과 최신 계정 상태를 검증한 뒤, 인증 필터와 같은 구성의
   `SessionAuthenticationStrategy.onAuthentication(...)`을 실행합니다. 세션 fixation
   방어와 현재 cookie repository를 사용하는 `CsrfAuthenticationStrategy`를 포함해야
   하며, 사용자 정의 컨트롤러에 자동 적용된다고 가정하지 않습니다.
2. 인증된 `SecurityContext`를 만들고 요청 처리 문맥에 설정한 뒤, 보안 필터와 같은
   `SecurityContextRepository.saveContext(...)`로 저장합니다. `SecurityContextHolder`만
   설정하면 다음 요청의 인증 보존을 보장하지 않습니다.
3. 업무 보안 문맥과 실제 framework 세션 저장까지 성공한 뒤 200을 반환합니다.
   저장 실패의 503·보조 문맥 폐기는 [이메일 로그인 계약](p0/api/02-auth.md#section-6-5)을
   따릅니다. JDBC 세션 저장과 업무 트랜잭션이 자동으로 원자적이라고 가정하지 않습니다.

**API 로그아웃**은 다음 순서로 처리합니다.

1. 실제 body를 최대 16,385바이트까지 읽어 16,384바이트 초과는 413, 미지원 Content-Type은
   415로 거부합니다. JSON은 `application/json`과 UTF-8을 사용하며, Content-Type 없는
   0바이트 요청도 허용합니다. 이후 CSRF → 로그인 → 실제 0바이트 구조 검증을 수행합니다.
   유효한 CSRF를 가진 비로그인은 401이며, 인증된 요청의 `{}`·`null`·공백도 400입니다.
2. 현재 `session_security`와 보호자 확인·PIN 관련 권한의 DB 폐기를 먼저 커밋합니다.
   DB 폐기가 실패하면 `503 AUTH_STATE_UNAVAILABLE`로 처리하고 성공 응답을 내지 않습니다.
3. 성공한 DB 폐기 뒤 `SecurityContextLogoutHandler`로 인증 문맥·세션을 정리하고,
   같은 cookie repository의 `CsrfLogoutHandler`로 CSRF를 정리합니다. 세션·CSRF 쿠키는
   발급 때와 같은 Path/Domain으로 만료시키고, 모든 정리가 성공한 뒤 본문 없는 204를
   반환합니다. JSESSIONID 만료는 세션 invalidate 뒤 표준 Spring Session 응답 처리와
   동일 CookieSerializer가 담당합니다. 물리 세션 삭제 실패도 503이며, 이미 커밋한 DB
   폐기를 복구하지 않습니다. 삭제가 늦어져도 이전 쿠키는 업무 문맥 검사에서 401입니다.

FE는 로그아웃 요청에 `credentials: "include"`와 현재 `X-XSRF-TOKEN`을 포함하고 body를
보내지 않습니다. 204 이후 GET `/api/v1/auth/csrf`로 토큰을 재획득합니다. 실패·네트워크
오류 후 POST를 자동 재시도하지 않습니다. 자세한 기준은
[로그아웃 계약](p0/api/02-auth.md#section-6-7)을 따릅니다.
인증 쿠키의 365일 발급·갱신은 위 JDBC 세션 정책을 따릅니다. 실제 OAuth·HTTPS 브라우저
연동은 D17 확정 후 SCRUM-129의 검증 범위입니다.

Spring Security 근거: [CSRF 수명주기](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html),
[인증 문맥 저장](https://docs.spring.io/spring-security/reference/servlet/authentication/session-management.html),
[로그아웃 처리](https://docs.spring.io/spring-security/reference/servlet/authentication/logout.html).

### 10.6 필터 실행 순서와 변경 기준

세션·인증 계약에 관련된 필터의 상대 순서를 아래에서 관리합니다. 요청 진입은 작은
order 값부터 진행하며, `H`는 `Ordered.HIGHEST_PRECEDENCE`(`Integer.MIN_VALUE`)입니다.

| 서블릿 필터 | order | 배치 이유 |
| --- | --- | --- |
| [ApiResponseHeadersFilter](../src/main/java/com/dodamdodam/backend/global/web/ApiResponseHeadersFilter.java) | `H` | 뒤 단계의 성공·실패 응답에 서버 생성 요청 ID와 `no-store`를 적용합니다. |
| [AuthStateErrorFilter](../src/main/java/com/dodamdodam/backend/auth/session/AuthStateErrorFilter.java) | `H + 1` | 세션 저장·쿠키 갱신을 감싸 예외를 변환하고, 로그인 최종 검증·실패 보상과 보호자·이메일 발급 응답 재검사를 수행합니다. |
| [SessionCookieRenewalFilter](../src/main/java/com/dodamdodam/backend/auth/session/SessionCookieRenewalFilter.java) | `H + 2` | Spring Session 저장 후, 실제 전송 전에 인증을 재검증하고 지속 쿠키를 기록합니다. |
| Spring Session `SessionRepositoryFilter` | `H + 50` | 요청의 HttpSession을 JDBC 세션으로 연결하고 응답 커밋 시 native 세션을 저장합니다. |
| Spring Security 위임 필터 (`springSecurityFilterChain`) | `-100` | [SecurityConfig](../src/main/java/com/dodamdodam/backend/global/config/SecurityConfig.java)의 보안 필터 체인을 실행합니다. |
| [ConversationStartResponseFilter](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationStartResponseFilter.java) | Security 위임 필터 order + 1, 기본 `-99` | 대화 시작 성공 응답을 보류하고 쿠키 갱신 후 생성·재전송 대상과 권한을 확인합니다. |
| [ConversationActionResponseFilter](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationActionResponseFilter.java) | Security 위임 필터 order + 1, 기본 `-99` | 이어하기·종료 POST의 빈 본문을 확인하고 발화 POST는 서블릿 파트 정리까지 업로드 슬롯으로 보호합니다. 세 경로 모두 쿠키 갱신 뒤에 응답 권한과 상태를 확인합니다. |
| [ChildHomeResponseFilter](../src/main/java/com/dodamdodam/backend/home/api/ChildHomeResponseFilter.java) | Security 위임 필터 order + 2, 기본 `-98` | 쿠키 갱신 후 별도 업무 Tx로 인증·현재 상태를 재검사해 최신 Home 본문과 길이를 반환합니다. |

`H + 50`과 `-100`은 각각 `SessionRepositoryFilter.DEFAULT_ORDER`와 `SecurityFilterProperties.DEFAULT_FILTER_ORDER`의 기본값입니다.
프레임워크 버전이나 필터 등록 설정을 변경할 때도 이 관계를 다시 확인합니다.

앞단 필터가 응답을 감싼 뒤 다음 필터를 호출하므로, 정상 응답의 관련 처리는 안쪽부터
진행합니다. 현재 저장·갱신 순서는 다음과 같습니다.

```text
Spring Session native 저장
→ SessionCookieRenewalFilter의 저장 상태 재조회·쿠키 갱신
→ 보관된 대화 시작·이어하기·종료·발화 POST 및 Home GET·HEAD의 최종 업무 검사
→ AuthStateErrorFilter의 로그인 최종 검증(로그인 요청일 때)
→ AuthStateErrorFilter의 보호자 권한 재조회(검사 성공 표식이 있는 400 미만 응답)
→ AuthStateErrorFilter의 이메일 발급 상태·PIN 문맥 재조회(발급 표식이 있는 400 미만 응답)
→ 실제 HTTP 응답 전송
```

대화와 Home 필터는 보안 체인이 반환되기 전에 요청의 로그인 문맥과 세션 ID를 확인합니다.
성공 본문은 `ContentCachingResponseWrapper`에 보관하고, `SessionCookieRenewalFilter.afterRenewal`로
세션 저장과 갱신 조회가 끝난 뒤에 업무 검사를 실행합니다. 이때 같은 캐시를 외곽 응답에 연결해
안쪽 필터의 커밋 콜백을 반복하지 않습니다. 일반 세션도 갱신 쿠키 발급 여부와 무관하게 같은 검사를 거칩니다.

**대화 시작 POST**

생성 201과 재전송 200은 새 업무 Tx에서 계정 → 현재 보안 문맥 → 소유 아이 → 반환 대상 대화 → 기존 link를 잠가 다시 읽습니다.
마지막으로 JDBC 저장 세션을 `FOR KEY SHARE`로 잠그고 최초 로그인 문맥과 대조합니다.
잠금 대기 뒤 DB `clock_timestamp()`로 start의 시간 우선순위, 당일 ACTIVE, 현재 연결을 확인합니다.
자정/기존 CLOSING 정리가 필요하면 기존 공통 조정기를 사용하며 새 대화나 link는 만들지 않습니다.
정상 종료 정리는 커밋한 뒤 403/409를 전달하고, 생성 Tx는 이미 커밋됐으므로 전송 거부로 되돌리지 않습니다.

검사 실패는 MVC가 일반 500으로 소비하지 않고 Part 2 필터까지 전달합니다. 아직 커밋되지 않은
성공 본문·Content-Length·Location·JSESSIONID 갱신 쿠키를 제거한 다음 기존 업무 오류 처리기로
403/404/409/500 JSON을 만듭니다. requestId·no-store·CORS는 유지합니다.
인증 무효/확인 장애는 기존 외곽 필터의 401/503 처리로 넘깁니다. 이미 전송한 바이트를 회수하거나
DB 판정과 네트워크 전송을 하나의 원자적 작업으로 보장하는 기능은 아닙니다.
현재 시작 API의 동기 MVC 응답에 적용하며, 후속 스트리밍/비동기 API는 별도 계약 검증이 필요합니다.

**이어하기·종료 POST**

이어하기는 갱신 중 대화가 CLOSING 또는 ENDED로 바뀌면 기존 발화 본문을 버리고 409를 반환합니다.
이용 시간이 끝나면 403입니다. 종료는 최신 확인서를 다시 조회해 처리가 끝났으면 202를 200으로 교체하고
`Retry-After`를 제거합니다. 종료 복구 기한에 도달하면 403을 반환합니다. 응답을 거절해도 앞서 커밋한 업무 결과는 유지합니다.

**음성 발화 POST 응답의 최종 검사**

`ConversationActionResponseFilter`는 음성 발화 POST에서만 인증과 슬롯 확보 뒤, multipart 파싱 전에 `Accept`를 확인합니다.
여러 헤더를 함께 읽고 UTF-8 JSON과 일치하는 범위 중 구체성이 높은 것을 우선합니다. 구체성이 같으면 높은 `q`를 사용합니다.
`Accept`와 `Content-Type`은 Spring 파싱 전에 매개변수의 원본 문법을 확인합니다. 등호 바로 앞뒤의 공백이나 탭은 거절하고
큰따옴표 안의 공백·등호와 세미콜론 뒤의 공백은 허용합니다.
문자셋 이름은 큰따옴표 안의 이스케이프를 해석하며 작은따옴표는 이름에 포함합니다. 이 규칙은 JSON 요청과 발화 키 파트에도 적용합니다.
지원하지 않는 문자셋이 있더라도 다른 응답 범위는 계속 검사합니다.
빈 목록, 단독 `*`, 잘못된 가중치, 허용되는 범위가 없는 요청은 본문 없는 `406`으로 거절하고 슬롯을 반환합니다.
허용되면 MVC와 예외 처리기 모두 선택한 JSON을 사용하므로 다른 후보의 문자셋이나 프로필이 오류 응답에 섞이지 않습니다.

음성 재전송에서는 디코딩 전후에 동일 키와 해시를 확인할 때 이미 처리 기한에 도달했다면 쿠키 갱신 전에
`FAILED/AI_TIMEOUT`을 커밋합니다. 갱신 중 로그아웃해도 다른 연결 세션은 새 발화를 접수할 수 있습니다.

`ConversationActionResponseFilter`는 보안 체인이 인증 문맥을 유지하는 동안 요청의 로그인 문맥을 확인하고 성공 본문을 보관합니다.
Spring Session이 필터 반환 시 JDBC 세션을 저장하고 `SessionCookieRenewalFilter`가 저장 세션을 조회한 뒤,
`TurnAcceptanceService.verifyResponse()`가 기존 대화 잠금으로 저장 세션·소유권·이용시간·대화 상태·연결을 판정합니다.
응답 검증에서 처음 기한 도달을 확인해도 만료를 먼저 커밋합니다. 만료 커밋 후에는 새 트랜잭션에서 소유권·대화 상태·원래 발화·연결을
다시 조회하고 저장 세션을 `FOR KEY SHARE`로 잠근 뒤 세션과 이용 시간을 확인합니다. 응답이 거절돼도 만료 결과는 유지됩니다.
이 판정은 종료 요청의 대화 상태 전이와 같은 잠금을 사용합니다. 검증 트랜잭션이 끝난 뒤 외곽 응답에 최종 JSON을 써서
응답 전송 중 DB 잠금을 해제한 상태를 유지합니다. 검증에 실패하면 기존 오류 형식을 사용하고 성공 본문과 인증 갱신 쿠키를 제거합니다.

**아이 Home GET·HEAD의 응답 재검사**

`ChildHomeResponseFilter`는 `@Component`와 `Ordered`로 서블릿에 한 번 등록하며,
`SecurityFilterProperties`의 실제 order + 2를 사용합니다. 대화 시작 필터와 대화 동작 응답 필터(이어하기·종료·음성 발화)는 모두 Security 직후 같은 순서에 등록되며 적용 경로가 겹치지 않습니다.

1. 정확한 `/api/v1/children/{childId}/home` 경로의 GET과 HEAD만 `ContentCachingResponseWrapper`로 감쌉니다.
   Spring MVC는 두 요청을 같은 GET 매핑으로 처리하며, writer/output stream과 `flushBuffer()`를 거쳐도 본문은 캐시에 보류됩니다.
2. Controller의 최초 조회 Tx가 끝나고 체인이 반환하면 성공 표식을 소비합니다.
   HTTP 200과 서버가 기록한 로그인 문맥·childId 표식이 모두 있을 때만 다시 조회합니다.
3. `AuthenticatedSessionService`로 요청 세션의 인증을 확인하고 최초 로그인 문맥과 대조합니다.
   쿠키 갱신 후 현재 세션 ID로 JDBC 저장 세션을 검증한 뒤 `ChildHomeService.getHome` 서비스 프록시를 호출합니다.
   최초 조회와 분리된 쓰기 가능 Tx에서 소유권·현재 DB 시각·미종료 대화·기존 연결 및 필요한 조건부 정리를 다시 확인합니다.
4. 새 `data` envelope를 UTF-8 JSON 바이트로 직렬화한 뒤 이전 캐시를 비우고 본문과
   `Content-Length`를 새 바이트 길이로 교체합니다. 자정 경과·CLOSING·ENDED·연결 소실은
   최신 availability/activeConversationId를 가진 200으로 반환합니다. GET은 `copyBodyToResponse()`로 본문을 전달합니다.

인증 무효 또는 인증 저장소 장애는 보류한 성공 본문·길이·Location·JSESSIONID 갱신 쿠키를
제거하고 기존 `AuthStateErrorFilter`의 401/503 처리로 넘깁니다. 소유권 소실은 기존 자녀
오류 처리기의 404, 업무 DB·예상하지 못한 재조회 실패는 기존 대화 오류 처리기의 500 envelope를
사용합니다. `X-Request-ID`·`no-store`·CORS와 다른 쿠키는 유지하고, 바깥 Spring Session 저장 및
쿠키 최종 재검사도 유지합니다. 이미 만들어진 오류 응답과 다른 API는 Home 재조회 대상이 아닙니다.
HEAD는 서블릿 처리 후 캐시의 성공·업무 오류 JSON을 복사하지 않습니다. `Content-Length`를 전달할 때는 최종 JSON 표현의
바이트 길이 또는 서블릿이 기록한 길이를 사용하며 실제 본문은 0바이트입니다. 외곽 인증 오류도 Tomcat의 HEAD 처리에 따라 본문 없이 전송됩니다.
표식은 재조회 전에 제거하고 서비스를 직접 호출하므로 재디스패치나 필터 재진입은 없습니다.
GET과 HEAD에는 기존 CSRF 정책과 전역 429 계약을 적용합니다.

Home 응답은 동기 MVC의 작은 JSON 전체를 캐싱하는 방식입니다. 스트리밍/비동기 전송으로 확대하거나
DB 판정과 네트워크 전송이 원자적이라고 가정하지 않습니다. 최초 조회에서 커밋된 조건부 정리는
후속 응답 거부로 되돌리지 않습니다. 상세 업무·FE 계약은 [대화 인계서 §12](CONVERSATION_HANDOFF.md#12-scrum-85-아이-home-구현과-최종-검증)를 따릅니다.

기존 `SessionCookieRenewalFilter`와 `AuthStateErrorFilter`의 응답 wrapper는
`OnCommittedResponseWrapper`로 전송 직전 처리를 연결합니다.
컨트롤러가 먼저 flush하거나 redirect해도 native 저장 결과를 확인한 뒤 쿠키를 기록합니다.
저장·재검증이 실패하면 바깥 `AuthStateErrorFilter`가 아직 전송되지 않은 성공 본문과
`Content-Length`·`Location`·인증 쿠키를 제거하고 401·403·503으로 처리합니다.
서버 요청 ID·`no-store`·CORS 헤더는 유지합니다. 로그아웃 만료 쿠키의 `Max-Age=0`은
갱신보다 우선합니다. 이미 전송된 응답은 재작성할 수 없습니다.

`GuardianAccessService.requireGuardianAccess` 성공 시에만 같은 요청의 계정·문맥 표식을
남기고, 응답 커밋 직전과 미커밋 종료 시 `verifyResponseAccess`로 현재 DB 권한을 다시
읽습니다. 표식 자체는 현재 권한을 보증하지 않으며 최초 기한이나 HTTP 세션의 guardian
속성을 재사용하지 않습니다. 일반 요청과 이미 오류 상태인 응답은 guardian 재검사 대상이
아닙니다. 재검사 대상의 늦은 guardian·인증 확인 예외는 MVC handler가 소비하지 않고
외곽 필터로 넘겨 성공 본문·헤더를 먼저 비웁니다. 명시적인 인증 확인 장애는 guardian
표식 없이도 같은503 경로를 사용하며 native 세션 재조회 실패도 포함합니다. guardian만
거부된 403은 일반 로그인을 폐기하지 않습니다. 이 연결은 동기 MVC 응답을 대상으로 합니다.

Spring Security **내부** 필터는 `HttpSecurity.addFilterBefore/After`의 상대 위치로 관리합니다.
`SecurityConfig`는 [Part1JsonRequestGuardFilter](../src/main/java/com/dodamdodam/backend/global/web/Part1JsonRequestGuardFilter.java)를
`Part2ContentTypeGuardFilter` 바로 앞에 등록합니다. 두 필터는 이 체인에 각각 한 번 등록하며,
`@Component`나 별도 서블릿 필터 등록을 추가하면 중복 등록 여부를 확인해야 합니다.
Part 1 검사 대상은 `POST /api/v1/auth/signup`, `POST /api/v1/auth/logout`, `POST /api/v1/children`,
`POST /api/v1/auth/email-verifications`, `POST /api/v1/auth/email-verifications/verify`,
`POST /api/v1/auth/login`, `POST /api/v1/auth/password-resets`, `POST /api/v1/guardian/pin`,
`POST /api/v1/guardian/pin/reset`, `POST /api/v1/guardian/unlock`, `POST /api/v1/guardian/lock`입니다. 이 경로들은
실제 스트림을 최대 16,385바이트까지 읽어 16,384바이트 초과를 형식 검사 전에 `413 REQUEST_TOO_LARGE`로 거부합니다.
Content-Length 누락·허위 값과 관계없이 실제 바이트를 기준으로 하며, `application/json`과
UTF-8만 허용합니다. 이 중 로그아웃과 보호자 잠금은 Content-Type 없는 0바이트 요청을 허용합니다.

크기·형식 검사를 통과한 본문은 동기 MVC용 request wrapper에 보관해 후속 코드가 다시
읽을 수 있습니다. 로그아웃과 보호자 잠금은 `EMPTY_BODY` 속성으로 실제 0바이트 여부를 확인합니다.
자녀 JSON은 로그인 검증 이후 [ChildController](../src/main/java/com/dodamdodam/backend/child/api/ChildController.java)에서
읽고 구조·입력 검증과 등록 서비스를 연결합니다. JSON 읽기 오류는 해당 컨트롤러에서만 400으로,
자녀 업무 예외는 [ChildExceptionHandler](../src/main/java/com/dodamdodam/backend/child/api/ChildExceptionHandler.java)에서
400/404/409/500으로 처리해 인증 저장소 장애 503과 구분합니다. guard에서 JSON을 먼저 파싱하지 않습니다.

이메일 로그인은 [로그인 구현 문서](PASSWORD_LOGIN.md)의 원문 입력·해시 포맷·CSRF 교체 계약을 따릅니다.
로그인 Controller는 엄격한 UTF-8 디코딩 후 JSON을 파싱해 잘못된 인코딩의 조용한 대체·자동 감지와 요청 인자 DEBUG 노출을 막습니다.
기존 세션 전략과 외곽 필터를 재사용하며 필터 순서는 변경하지 않습니다.

[Part2ContentTypeGuardFilter](../src/main/java/com/dodamdodam/backend/global/web/Part2ContentTypeGuardFilter.java)는
Part 1 전송 검사 뒤, `CsrfFilter` 바로 앞에서 대화 시작과 음성 발화 제출 POST의 최상위 Content-Type을 확인합니다.
대화 시작은 `application/json`과 생략 또는 UTF-8인 charset을 허용하고, 음성 발화 제출은 `multipart/form-data`를 허용합니다.
Part 1 JSON 요청과 대화 시작·음성 발화의 `Content-Type`을 여러 줄로 보내면 같은 값을 반복해도 415를 반환합니다.
대화 이어하기·종료 POST는 Part 2 전송 검사를 건너뛰고 CSRF·로그인 뒤 `ConversationActionResponseFilter`에서 본문이 비어 있는지 확인합니다.
이 경로의 비어 있지 않은 본문은 multipart 파싱 없이 `400 VALIDATION_FAILED`로 거부합니다.
그 외 미지원 multipart 요청은 OAuth와 MVC가 파라미터·파트를 읽기 전에 `415 UNSUPPORTED_MEDIA_TYPE`으로 거부합니다.
공유 임시 공간에는 업로드 슬롯을 확보한 발화 요청만 multipart 원본을 저장할 수 있습니다.
대화 시작과 음성 발화 제출 POST의 Content-Type 누락·미지원·문법 오류에는 CSRF·로그인 전에 415를 반환합니다.
오류 코드는 대화 시작 `UNSUPPORTED_MEDIA_TYPE`, 음성 발화 제출 `AUDIO_FORMAT_UNSUPPORTED`입니다.
음성 발화 제출의 `Content-Length`가 `spring.servlet.multipart.max-request-size`를 초과하면
본문을 읽지 않고 CSRF 검사 전에 `413 AUDIO_TOO_LARGE`를 반환합니다. 길이를 알 수 없는 요청은 CSRF·인증과 업로드 슬롯 검사 후
multipart 파서에서 크기를 검사하며, 파싱을 마치면 마지막 경계 뒤의 본문까지 포함해 전체 한도를 확인합니다.
음성 업로드는 원본 `boundary`의 인용 부호와 이스케이프를 처리한 뒤 같은 값을 파트 수 검사와 Tomcat 파서에 전달합니다.
Tomcat이 메일 헤더 형식으로 다시 해석하는 일을 막기 위해 파싱하는 동안에만 내부 `boundary*`로 인코딩하고
원래 `Content-Type`을 복원합니다. 클라이언트가 보낸 `boundary*`는 거절합니다.
Tomcat 버전을 변경하면 `VoiceTurnPostTests`에서 경계값 일치·불일치와 확장 매개변수 사례를 다시 확인합니다.
JSON 구조 검증과 multipart 파싱·음성 파일 읽기는 CSRF·로그인 이후에 수행합니다.
[ConversationMediaTypeExceptionHandler](../src/main/java/com/dodamdodam/backend/conversation/api/ConversationMediaTypeExceptionHandler.java)는
대화 시작 컨트롤러에서 발생한 MVC 미지원 미디어 타입 예외도 415로 변환하며,
다른 컨트롤러와 공통 예외 처리기의 동작은 변경하지 않습니다.
관련 검사 순서는 다음과 같습니다.

```text
CORS → 전역 API_IP 예약 → Part 1 전송 크기·Content-Type → Part 2 Content-Type·음성 요청 길이 → CSRF → 조건부 업무 세션 인증 → 본문·업무 검증
```

CORS가 요청을 종료하거나 앞 단계가 거부하면 뒤 단계는 실행되지 않습니다.

[GlobalApiRateLimitFilter](../src/main/java/com/dodamdodam/backend/global/web/GlobalApiRateLimitFilter.java)는
Security 내부에서 Part 1 전송 필터 바로 앞에 한 번 등록합니다. `/api/v1/**`, `/oauth2/**`,
`/login/oauth2/**`의 조회·polling·재시도도 같은 IP 예산300회/60초에 포함하며 초과 시429를
전송 검사보다 먼저 반환합니다. health/static은 제외합니다. 정상 preflight는 CORS에서 종료됩니다.
서블릿 request wrapper를 벗긴 연결 주소를 사용하므로 임의의 `Forwarded`/`X-Forwarded-For`로
예산을 새로 만들지 않습니다. 프록시 뒤에서는 프록시 연결 IP의 예산을 공유하며 신뢰 프록시 구성·부하와
실제 운영값은 D17 검증 대상입니다. `server.forward-headers-strategy=framework` 기준입니다.

이메일 발급은 전역 예산을 다시 예약하지 않습니다. 구조 검증 뒤 발급 subject/IP/cooldown을 별도
Tx로 함께 예약하고, 업무 Tx에서 실제 최신 created_at+60초를 다시 검사합니다. SMTP는 업무 커밋 뒤
호출합니다. 성공 결과는 id와 KST 만료 시각뿐이며 정상·decoy의 응답 구조·길이를 같게 유지합니다.
인증번호와 토큰은 실제 발급·검증 DB 시각에 각각 600초를 더해 저장하고 소수 초 6자리까지 반환합니다.
Flyway V9는 토큰 발급 시 사용한 응답 정밀도를 표시합니다. 이전 토큰은 당시 안내한 초에 만료됩니다.
공개 목적은 같은 발송 경로, PIN 목적은 검증한 계정 이메일을 사용합니다.

발급 marker는 HttpSession이 아닌 request에만 둡니다. 발송 뒤와 실제 전송 직전 DB를 새로 읽고
PIN 이메일·문맥/generation/현재 PIN 버전이 바뀌었으면 해당 발급만 폐기한 뒤401/목적별403으로
거부합니다. 확인 장애는503입니다. 기존 native 세션 검증·지속 쿠키·guardian 응답 검사도 유지합니다.
민감 성공 본문·Location·JSESSIONID 갱신 쿠키를 보내기 전에 비우며 이미 전송한 bytes를 회수하지는 못합니다.
[LoginSessionAuthenticationStrategy](../src/main/java/com/dodamdodam/backend/auth/session/LoginSessionAuthenticationStrategy.java)는
인증 성공 시 호출되는 전략이며, 실행 절차는 10.5절의 공유 로그인 계약을 따릅니다.

필터를 추가·삭제·이동할 때는 같은 변경에서 이 절의 **등록 위치·현재 순서·배치 이유·영향받는
요청/응답 흐름**을 갱신합니다. 변경 이유와 검증 결과는 해당 PR에 남깁니다.
`SessionCookieLifecycleTests`·`LoginSessionPersistenceTests`·`LogoutContractTests`·
`CsrfLifecycleContractTests` 등 관련 계약 테스트로 저장 후 갱신, 실패 시 성공 응답 차단,
로그아웃 만료, 오류 우선순위를 확인하고 필요한 동작 사례를 보완합니다.
`Part1JsonRequestGuardTests`는 크기 경계·UTF-8 재읽기·Content-Length 누락/허위와 제한 읽기를,
`LogoutContractTests`는 기존 로그아웃 계약과 자녀 경로의 413/415 → CSRF 순서를 확인합니다.
`global.web.Part2ContentTypeGuardFilterTests`는 대화 시작 형식·UTF-8·본문 미소비·경로 격리를,
`conversation.api.ConversationCreationContractTests`는 PostgreSQL에서 시작 요청의 415 우선순위와
정상 201/200·입력 400·인증 401·CSRF 403·소유권 404를 확인합니다.
`conversation.api.ConversationMediaTypeExceptionHandlerTests`는 필터 밖 MVC 예외의 415와 처리 범위를 확인합니다.
`conversation.api.VoiceTurnPostTests`는 전역 429 → 음성 POST 형식 415·전체 요청 길이 413 → CSRF 403 순서와 인증 이후 multipart 파싱을 확인합니다.
`home.api.ChildHomeControllerTests`는 Home 필터의 단일 등록·Security 상대 순서와 기본 HTTP 계약을,
`home.api.ChildHomeResponseFilterTests`는 writer/output stream/flushBuffer, 오류 전환 시 본문·길이·쿠키 처리와 다른 경로 격리를 확인합니다.
`home.api.ChildHomeContractTests`는 실제 PostgreSQL·Spring Session JDBC·HTTP에서 응답 준비 후 자정·종료·
세션 무효화·연결 소실과 DB 잠금 경합·장애·429를 검증합니다. latch/ResponseGate로 순서를 고정하며
운영 인증·SQL·트랜잭션·상태 전이는 실제 실행합니다. SCRUM-202 검증은 최초 조회가 끝난 시점에 자녀 또는 JDBC 세션을
삭제할 수 있도록 같은 ResponseGate를 사용합니다. HEAD는 기존 CORS 허용 메서드 범위에 포함되지 않아 `Origin` 없이 보냅니다.
실제 HTTP 연결을 닫을 때까지 읽어 정상 HEAD 200, 자녀 삭제 HEAD 404, 세션 삭제 HEAD 401에서 헤더 뒤 본문이 0바이트인지 확인합니다.
Home 테스트는 `./gradlew test --tests "com.dodamdodam.backend.home.*"`로 실행합니다.

일반 Home 경로의 업무 판정 시각은
`AuthenticatedSessionService.requireCurrentStoredSessionCheckedAt()`의 반환값이고, 대화 종료 조정기 경로는
`ConversationRepository.currentTime()`의 반환값을 사용합니다. 경계 테스트의 `now(at)`는 인증 반환값에 사용하는
`homeClock`과 저장소 `currentTime()` spy의 반환값을 같은 `at`으로 함께 설정합니다.
인증 spy는 `invocation.callRealMethod()`로 실제 인증 검사와 SQL을 먼저 실행한 뒤 `homeClock`의 시각을 반환합니다.
DB 서버 시계 자체를 바꾸는 방식은 아니며, 저장소 시각만 고정하면 자정 경계에서 두 경로의 KST 날짜가 달라질 수 있습니다.
마지막 인증 검사는 생략하지 않고, 그 반환 시각으로 정리와 함께 확정된 업무 판정 시각을 덮어쓰지 않는지도 검증합니다.
재실행은 `.\gradlew.bat test --tests "com.dodamdodam.backend.home.*"`이며 최종 전체 검증은 `.\gradlew.bat clean check`입니다.
`child.api.ChildRegistrationContractTests`는 실제 JDBC 세션으로 등록 201·Location·공개 프로필,
입력 400·인증 401·CSRF 403·소유권 404·중복 409·업무 저장 500·인증 저장 503을 검증합니다.
`child.application.ChildRegistrationConcurrencyTests`는 실제 HTTP 요청과 `pg_locks`/`pg_blocking_pids`로
동시 등록의 잠금 대기를 확인합니다. 같은 계정은 201/409와 한 행, 다른 계정은 같은 애칭으로도
독립 등록을 검증하며, 테스트 전용 응답 advice와 latch로 등록 커밋 후 폐기 순서를 고정합니다.
응답 직전 재검사에서 폐기를 확인하면 자녀 본문·Location 없이 401을 반환하고 세션 쿠키를
갱신하지 않습니다. 같은 계정으로 다시 로그인한 뒤 등록 POST를 반복하지 않고
`GET /api/v1/children`에서 이미 커밋된 아이 한 명을 복구하는지 확인합니다.

[SCRUM-81](https://dodamdodam.atlassian.net/browse/SCRUM-81)의 `CurrentAccountHttpTests`는
실제 JDBC 세션으로 [아이 목록과 계정의 PIN 상태](CURRENT_ACCOUNT.md#프로필-선택과-등록-결과-확인)를 대조합니다.
두 GET 모두 응답 직전에 세션을 잃으면 401, 인증 상태 확인에 실패하면 503을 반환하며
아이 정보와 갱신 쿠키를 노출하지 않습니다. 목록의 아이 ID만으로는 접근 권한을 증명할 수 없습니다.
Part 2의 Home과 대화 시작은 `requireAuthenticatedSession` 뒤 `requireChildAccess`로 소유권을 다시 확인하며
미소유·미존재 아이는 모두 `404 RESOURCE_NOT_FOUND`로 처리합니다.
신규 가입부터 홈까지 실기기 검증은 [SCRUM-133](https://dodamdodam.atlassian.net/browse/SCRUM-133)에서 진행합니다.

**전체 Spring 구성과 요청·응답 흐름**

실선은 요청·처리 순서, 점선은 설정·의존 호출입니다. 보안 체인의 숫자는 현재 실행 순서이며,
조건에 맞는 요청만 로그인·로그아웃 경로로 분기합니다. 인코딩·관측·forwarded header·MVC
보조 필터는 생략하고 세션·인증 관련 서블릿 필터와 Security 내부 필터를 표시했습니다.

```mermaid
flowchart TB
    CLIENT["브라우저 / API 클라이언트"]
    subgraph SERVLET["서블릿 필터: 요청 진입"]
        HEADERS["ApiResponseHeadersFilter · H<br/>요청 ID · no-store"]
        ERROR["AuthStateErrorFilter · H + 1<br/>오류 변환 · 로그인 실패 보상 · guardian/이메일 재검사"]
        COOKIE["SessionCookieRenewalFilter · H + 2<br/>응답 전 갱신 wrapper"]
        SESSION["SessionRepositoryFilter · H + 50<br/>HttpSession ↔ JDBC"]
        PROXY["springSecurityFilterChain · -100"]
        CONVERSATION["대화 필터 · 모두 기본 -99<br/>ConversationStartResponseFilter · 시작 응답 보호<br/>ConversationActionResponseFilter<br/>이어하기·종료 빈 본문 검사 / 발화 업로드 슬롯"]
        HOME_RESPONSE["ChildHomeResponseFilter · 기본 -98<br/>Home 본문 캐싱 · 최신 상태 교체"]
        HEADERS --> ERROR --> COOKIE --> SESSION --> PROXY
    end
    subgraph SECURITY["SecurityConfig: SecurityFilterChain 내부"]
        INITIAL["1 DisableEncodeUrlFilter<br/>2 WebAsyncManagerIntegrationFilter<br/>3 SecurityContextHolderFilter<br/>4 HeaderWriterFilter"]
        CORS["5 CorsFilter"]
        RATE["6 GlobalApiRateLimitFilter<br/>API/OAuth IP 예산 별도 커밋 · 429/503"]
        GUARD["7 Part1JsonRequestGuardFilter<br/>Part 1 대상 POST 크기 413 · 형식 415<br/>UTF-8 본문 보관 · 로그아웃·보호자 잠금 EMPTY_BODY"]
        PART2["8 Part2ContentTypeGuardFilter<br/>형식·미지원 multipart 415 · 음성 요청 길이 413<br/>이어하기·종료 POST 제외"]
        CSRF["9 CsrfFilter<br/>실패 403 CSRF_INVALID"]
        OAUTH["10 OAuth2AuthorizationRequestRedirectFilter<br/>11 OAuth2LoginAuthenticationFilter"]
        INTERMEDIATE["12 SecurityContextHolderAwareRequestFilter<br/>13 AnonymousAuthenticationFilter<br/>14 SessionManagementFilter<br/>15 ExceptionTranslationFilter"]
        AUTHZ["16 AuthorizationFilter<br/>공개 경로 허용 / 보호 경로 공통 인증 검사"]
        INITIAL --> CORS --> RATE --> GUARD --> PART2 --> CSRF --> OAUTH --> INTERMEDIATE --> AUTHZ
    end
    CLIENT --> HEADERS
    PROXY --> INITIAL
    AUTHZ -->|허용| CONVERSATION
    CONVERSATION --> HOME_RESPONSE --> MVC["DispatcherServlet → Controller"]
    MVC -->|POST /api/v1/auth/logout| LOGOUT["AuthLogoutController<br/>공통 인증 재확인 → 0바이트 검사<br/>업무 폐기 커밋 → 표준 세션·CSRF 정리 → 204"]
    MVC -->|POST /api/v1/auth/email-verifications| EMAIL["EmailVerificationController<br/>조건부 인증 → 닫힌 입력 → 제한 예약<br/>목적별 snapshot/발급 커밋 → SMTP/실패 보상"]
    EMAIL --> SAVE

    subgraph LOGIN["SessionConfig: 공유 로그인 연결"]
        STRATEGY["LoginSessionAuthenticationStrategy<br/>업무 문맥 교체 → native ID 교체<br/>인증 UUID 저장 · CSRF 교체"]
        CONTEXT["DelegatingSecurityContextRepository<br/>RequestAttribute + LoginSecurityContextRepository"]
        LIFE["SessionLifecycleService<br/>저장 직후·응답 전 실제 저장 확인<br/>실패 시 새 업무 문맥·native 세션 폐기"]
        STRATEGY -->|전략 완료 후 인증 문맥 저장| CONTEXT
        STRATEGY -. 업무 문맥 생성 .-> LIFE
        CONTEXT -. 저장 결과 확인 .-> LIFE
    end
    OAUTH -. 인증 성공 .-> STRATEGY
    FUTURE["후속 이메일 로그인 · SCRUM-78<br/>자격 검증 후 전략 호출·문맥 저장"] -. 연결 계약 .-> STRATEGY
    OAUTHCONFIG["OAuth2ClientConfig<br/>Google · Kakao ClientRegistration"] -. 공급자 설정 .-> OAUTH
    CONTEXT -->|로그인 성공 응답| SAVE
    MVC -->|대화·Home 성공| PART2_CACHE["로그인 문맥·세션 ID 확인<br/>성공 본문 보관"]
    PART2_CACHE --> SAVE
    MVC -->|그 외 응답| SAVE
    LOGOUT --> SAVE

    subgraph DATA["검증 서비스와 PostgreSQL 저장소"]
        AUTH["AuthenticatedSessionService<br/>native · principal · UUID 결합 검사<br/>DB 폐기·버전·만료 검사"]
        BUSINESS["SessionSecurityRepository<br/>계정 → 문맥 → PIN 잠금<br/>업무 자격 원자적 폐기"]
        NATIVE["JdbcIndexedSessionRepository<br/>일반 인증 timeout -1 · 익명 30분<br/>즉시 저장 · 명시적 ID 삭제"]
        GUARDIAN["GuardianAccessService · GuardianAccessRepository<br/>요청의 계정·문맥으로 guardian 기한·PIN 버전 재검사"]
        RATE_REPO["AuthRateLimitService · AuthRateLimitRepository<br/>별도 예산 Tx · 정렬 잠금 · DB 시각"]
        EMAIL_SERVICE["EmailVerificationIssuanceService<br/>목적 판정 · snapshot · 발급/응답 재검사"]
        DELIVERY["EmailVerificationDeliveryService<br/>커밋 뒤 SMTP · 실패 id 단위 폐기"]
        BIZDB[("accounts · session_security · guardian_pins<br/>email_verifications · auth_rate_limits<br/>Flyway V2–V3, V5, V7")]
        SESSIONDB[("SPRING_SESSION<br/>SPRING_SESSION_ATTRIBUTES · Flyway V1")]
        AUTH -. 현재 문맥 확인 .-> BUSINESS
        BUSINESS --> BIZDB
        GUARDIAN --> BIZDB
        RATE_REPO --> BIZDB
        EMAIL_SERVICE --> BIZDB
        EMAIL_SERVICE --> DELIVERY
        DELIVERY -. 실패 보상 .-> BIZDB
        NATIVE --> SESSIONDB
    end
    AUTHZ -. 보호 경로 검사 .-> AUTH
    LOGOUT -. 인증 검사 .-> AUTH
    RATE -. 단독 전역 예약 .-> RATE_REPO
    EMAIL -. PIN 목적 인증 .-> AUTH
    EMAIL -. 발급 .-> EMAIL_SERVICE
    EMAIL_SERVICE -. 발급 예산 예약 .-> RATE_REPO
    LOGOUT -. 현재 문맥·guardian·PIN 폐기 .-> BUSINESS
    LIFE -. 생성·실패 보상 .-> BUSINESS
    LIFE -. 실제 저장 재조회·실패 삭제 .-> NATIVE
    LIFE -. 공통 검증 재사용 .-> AUTH
    SESSION -. native 읽기·저장·삭제 .-> NATIVE
    CONTEXT -. HttpSession을 통한 인증 문맥 저장 .-> NATIVE
    INITIAL -. 인증 문맥 로드 .-> CONTEXT

    subgraph RESPONSE["응답: 안쪽에서 바깥쪽, 실제 전송 전"]
        SAVE["1 Spring Session native 저장·쿠키 기록"]
        RENEW["2 SessionCookieRenewalFilter<br/>저장 상태 재검사 → 유효한 인증 쿠키 365일 갱신<br/>로그아웃 Max-Age=0 우선"]
        FINAL_CHECK["대화 POST 및 Home GET·HEAD<br/>접근 권한과 최신 상태 확인 후 업무 Tx 종료"]
        VERIFY["3 AuthStateErrorFilter<br/>로그인 최종 검증 · guardian/이메일 응답 재검사"]
        WIRE["4 HTTP 응답 전송"]
        SAVE --> RENEW
        RENEW -->|보관된 대화·Home 성공 응답| FINAL_CHECK --> VERIFY
        RENEW -->|그 외| VERIFY
        VERIFY --> WIRE
    end
    RENEW -. 실제 저장 재조회 .-> NATIVE
    RENEW -. 재검증 .-> AUTH
    VERIFY -. 로그인일 때 .-> LIFE
    VERIFY -. guardian 표식이 있는 성공 응답 .-> GUARDIAN
    VERIFY -. 이메일 표식이 있는 성공 응답 .-> EMAIL_SERVICE
    COOKIECONFIG["Boot CookieSerializer<br/>JSESSIONID · HttpOnly · Path=/ · SameSite · Secure"] -. 동일 설정 사용 .-> RENEW
    COOKIECONFIG -. 동일 설정 사용 .-> SESSION
    ERROR -. 처리 가능한 실패 .-> FAILURE["오류 응답<br/>성공 본문·길이·Location·인증 쿠키 제거, 공통 헤더 보존<br/>인증 무효 401 / guardian 확인 필요 403 / 확인 장애 503"]
    FAILURE --> WIRE
    WIRE --> CLIENTOUT["클라이언트 응답 수신"]
```

OAuth callback은 인증 필터에서 응답을 끝낼 수 있어 항상 Controller까지 진행하지 않습니다.
`SessionConfig`의 전략·문맥 저장소를 후속 로그인도 공유하며, 실제 공급자 인증 결과를 계정
UUID principal로 연결하는 작업은 SCRUM-93 범위입니다. DB 연결·JdbcTemplate·트랜잭션·Flyway는
Spring Boot 자동 구성을 사용합니다. 세션 저장과 업무 폐기는 서로 다른 트랜잭션이므로,
`session_security`를 다시 확인하고 실패 시 보상하는 절차가 필요합니다.

`SessionConcurrencyTests`는 실제 HTTP 요청을 latch로 정지시켜 **이전 요청의 세션 조회 →
로그아웃/재로그인 완료 → 이전 요청의 늦은 저장** 순서를 검증합니다. 늦은 응답과 이전 쿠키는
401이며, 폐기된 문맥·guardian·PIN 자격이 복구되지 않고 재로그인한 새 세션은 유지되어야 합니다.

### 10.7 Backend 공통 권한 사용과 Part 2 인계

[SCRUM-96](https://dodamdodam.atlassian.net/browse/SCRUM-96)은 기존 로그인·자녀 소유권
서비스와 DB 기준 보호자 검사를 공통으로 제공합니다. 제품별 적용 경로·응답 DTO는
[공통 API](p0/api/01-common.md#section-3)와 각 operation이 기준이며, 아래는 현재 코드의 사용법입니다.

**호출 순서와 반환값**

```java
var authenticated = authentication.requireAuthenticatedSession(request);
var child = children.requireChildAccess(authenticated.accountId(), childId);
// conversation/turn 경로는 이 위치에서 아래의 리소스 관계를 검사한다. 실패는 404다.
var until = guardian.requireGuardianAccess(request, authenticated); // 보호자 경로에만 적용
```

- `authentication`은 `auth.session.AuthenticatedSessionService`, `children`은
  `child.application.ChildService`, `guardian`은 `guardian.application.GuardianAccessService`다.
  `accountId`·`securityContextId`는 같은 요청에서 검증한 `AuthenticatedSession`에서만 얻는다.
- `requireChildAccess`는 소유 `ChildView`를 반환한다. 내부 AI 입력 등에 쓰는
  `getChildContext(childId)`도 인증·소유권 검사를 마친 뒤 호출한다.
- `requireGuardianAccess`는 현재 문맥과 PIN이 유효하고 기한이 DB 시각보다 미래일 때만
  `OffsetDateTime` 기한을 반환한다. 기한과 DB 시각이 같으면 403이다. 다른 문맥의 확인이나
  오래된 HTTP 세션 속성은 사용할 수 없다. 조회로 기한·PIN·문맥을 갱신하지 않는다.
- 반환한 기한은 요청 이후의 권한을 보증하지 않는다. 성공 시 요청 표식이 남아 §10.6의
  응답 직전 DB 재검사가 적용된다. 소비자가 기한을 캐시하거나 직접 필터를 추가할 필요는 없다.

전송 크기·형식 → CSRF → 로그인 → 구조 → 소유권·리소스 관계 → 필요한 guardian →
업무 상태 순서로 검사한다. 현재 전송 guard의 적용 경로는 §10.6에 한정되어 있으며,
후속 API의 형식·크기·요청량 제한은 각 구현에서 연결해야 한다.

**대화·발화 소비자의 관계 검사**

[SCRUM-86](https://dodamdodam.atlassian.net/browse/SCRUM-86) /
[SCRUM-88](https://dodamdodam.atlassian.net/browse/SCRUM-88) /
[SCRUM-111](https://dodamdodam.atlassian.net/browse/SCRUM-111) 연동에서는 검증한 자녀 아래의
리소스임을 guardian·업무 상태 검사보다 먼저 확인해야 한다.

- 대화 조회는 요청 `conversationId`와 검증된 `child.childId()`를 함께 조건으로 사용한다.
- 발화 조회는 위 자녀·대화 조건에 `conversation_turns.conversation_id`와 요청 `turnId`까지
  결합한다. 경로의 ID들이 각각 존재하는 것만으로 관계 검사를 마친 것으로 간주하지 않는다.
- 미존재·미소유·잘못된 조합은 모두 `404 RESOURCE_NOT_FOUND`다. 관계 확인 전 상태·텍스트·
  음성을 노출하지 않고, 이후 실제 업무 조회·갱신에도 같은 자녀·리소스 조건을 유지한다.
- 응답에는 해당 operation이 허용한 DTO 필드만 매핑한다. `AuthenticatedSession`,
  `GuardianAccessState`, 저장소 row, PIN 해시·보안 문맥·예외 원인을 그대로 직렬화하지 않는다.
  보호자 기록과 아이 대화의 차이는 [기록 API](p0/api/05-records.md)와
  [대화 API](p0/api/06-conversations.md)를 따른다.

**공통 오류와 응답 처리**

일반 오류 본문은 `error.code/message/requestId/fields`이며 `fields`는 없으면 `[]`다.
`requestId`는 서버의 `X-Request-ID`와 같고 `Cache-Control: no-store`를 유지한다.
원문 입력·자격·금지 텍스트·SQL을 메시지나 검증 필드에 복사하지 않는다.

| 상황 | 현재 공통 처리 |
| --- | --- |
| 현재 로그인 문맥 없음·불일치·폐기·만료 | `401 AUTHENTICATION_REQUIRED` |
| CSRF 누락·불일치 | `403 CSRF_INVALID` |
| 잘못된 UUID·JSON 등 구조 오류 | `400 VALIDATION_FAILED` |
| 자녀 미존재·미소유 | `404 RESOURCE_NOT_FOUND` |
| 현재 guardian 없음·만료·PIN 없음·PIN 버전 불일치 | `403 GUARDIAN_UNLOCK_REQUIRED` |
| 기존 자녀 등록 제한 | `409 CHILD_LIMIT_REACHED` |
| 인증·guardian 상태 확인 장애 | `503 AUTH_STATE_UNAVAILABLE` |
| 자녀 업무 DB 장애·예상하지 못한 MVC 업무 오류 | `500 INTERNAL_ERROR` |

소비자의 관계 오류도 같은404를 사용한다. PIN 미설정의 guardian 검사403과 후속 PIN
unlock/reset operation의409 `PIN_NOT_SET`은 구분한다. 추가 업무 오류·특수 응답은
[오류 계약](p0/api/08-errors-and-validation.md#section-9)을 따른다.
MVC는 `ApiErrorResponses.body`, 필터는 `ApiErrorResponses.write`를 재사용한다.
§10.6의 늦은 재검사 실패는 외곽 필터로 전달해 준비된 성공 본문·길이·Location·세션 쿠키를
제거한 뒤401/403/503을 출력한다. guardian만 거부된403은 일반 로그인과 대화 연결을 폐기하지 않는다.
이미 전송된 bytes를 회수하거나 업무 커밋을 자동으로 롤백하는 기능은 아니다.

**트랜잭션·잠금과 남은 연결 작업**

권한 조회는 행 잠금을 잡지 않는다. 변경 트랜잭션에서 현재 로그인 문맥을 잠글 때는
`SessionSecurityRepository.requireCurrentContextForUpdate(accountId, securityContextId)`를
사용할 수 있다. 기존 트랜잭션이 필수(`MANDATORY`)이며 `accounts → session_security` 순서다.
이 함수만으로 guardian 권한까지 잠그거나 미래의 유효성을 보증하지는 않는다.
PIN·challenge를 변경하는 경로는 [ERD §8.1](p0/Integrated_ERD_Design.md#81-잠금커밋-원칙)의
`accounts → session_security → guardian_pins → email_verifications → PIN_FAILURE_ACCOUNT`
중 필요한 행을 같은 순서로 잠그고, 같은 종류의 여러 행은 ID 순으로 처리한다.
잠금 뒤 최신 DB 시각·버전으로 재검사하며 메일·AI 외부 호출 중 업무 잠금을 유지하지 않는다.
Part 2의 자녀→대화→발화/연결/음성 잠금 확장은 같은 절의 기술 설계로, 실제 SQL·교착·경합
검증은 해당 소비자 작업에서 수행한다.

| 후속 작업 | 이번 공통 기반 이후 구현·검증할 것 |
| --- | --- |
| [SCRUM-82](https://dodamdodam.atlassian.net/browse/SCRUM-82) | PIN 생성과 일회성 권한 소비. 설정 성공이 자동 unlock을 대신하지 않는다. |
| [SCRUM-97](https://dodamdodam.atlassian.net/browse/SCRUM-97) | PIN 확인 성공 시 현재 문맥에 DB 시각 기준 최대1800초·실제 문맥 만료 이내의 기한과 최신 PIN 버전을 기록한다. |
| [SCRUM-83](https://dodamdodam.atlassian.net/browse/SCRUM-83) | PIN 변경과 버전 증가로 기존 guardian 무효화·관련 일회성 권한 폐기. 자동 unlock 없음. |
| SCRUM-86/88/111 등 실제 소비자 | Part 2 모델·migration·API에서 관계 검사와 허용 DTO를 적용하고 각 권한·상태·응답 경합을 연동 검증한다. |

이 절의 SCRUM-96 공통 기반은 V5 `guardian_pins` 스키마와 조회·판정 함수를 제공한다.
해당 작업의 정상 권한과 경합은 합성 DB fixture와 테스트 전용 소비자로 검증했다.
현재 구현된 Part 2의 스키마·시작·응답 보호·종료 조정기와 후속 책임은
[대화 공통 기반 인계서](CONVERSATION_HANDOFF.md)에서 함께 관리한다.
아이 등록 시 지원하는 캐릭터는 [아이 프로필 명세](p0/api/03-children.md#section-4-6)를 따른다.
PIN 발급부터 후속 Part 2 API까지의 실제 연동 인수와 AI wire·운영 OAuth/HTTPS 설정은 각 기존 작업 범위로 유지한다.

### 보호자 잠금 검증

[SCRUM-98](https://dodamdodam.atlassian.net/browse/SCRUM-98)의
[아이 화면 전환 절차](CURRENT_ACCOUNT.md#아이-모드로-전환할-때)는 로그인 문맥을 유지합니다.
`SessionSecurityRepository.lockGuardian`은 계정 → 현재 문맥 → 미사용 PIN 인증 행 순으로 잠그고
DB 시각으로 문맥을 다시 확인합니다. 한 트랜잭션에서 보호자 기한·확인 당시 PIN 버전을 비우고
`setup_generation`을 1 증가시키며 이 문맥의 미소비·미폐기 `PIN_SETUP`과 `PIN_RESET`을 폐기합니다.
기존 PIN, 오답 이력, 차단 기한과 PIN 요청 예산은 유지합니다. 로그아웃은 문맥과 세션까지 폐기합니다.

```sh
./gradlew --no-daemon test --tests '*SessionCredentialRevocationTests' --tests '*LogoutContractTests' \
  --tests '*GuardianUnlockHttpTests' --tests '*EmailVerificationHttpTests' --tests '*GuardianAccessConcurrencyTests' \
  --tests '*GuardianConversationDetailContractTests' --tests '*ConversationResumeContractTests'
```

기록의 전송 전 재검사에서 잠금을 확인하면 준비한 본문을 버리고 403을 반환합니다.
대화는 잠금 직후 `resume`을 다시 호출하기 전에 ACTIVE 상태와 두 로그인 문맥의
`conversation_session_links` 행이 그대로인지 비교합니다. 새 연결을 만들어 통과하는 경우를 걸러냅니다.

## 11. FastAPI·AI 팀 연동 기준

- FastAPI의 일반적인 로컬 port는 `8000`으로 예약하되 실제 AI 저장소 설정을
  계약의 기준으로 삼습니다.
- Backend와 FastAPI는 PostgreSQL table을 공동 소유하지 않습니다.
- 요청·응답 DTO, timeout, retry 가능 여부, 오류 형식을 API 계약으로 기록합니다.
- 장시간 AI 작업은 향후 비동기 job 또는 queue가 필요한지 별도로 결정합니다.
- RAG와 vector 검색은 현재 넣지 않습니다. 필요해지면 AI 팀이 vector 생성과 검색을
  소유할지, Backend가 pgvector를 소유할지 데이터 흐름부터 결정합니다.
- AI 팀이 PostgreSQL을 선택하더라도 서비스별 database/schema와 migration 책임을
  분리합니다.

## 12. Docker 실행 방식

### 방식 A: IntelliJ/Spring Boot + PostgreSQL 컨테이너

일상 개발의 권장 방식입니다. IntelliJ에서 main class를 실행하면 Spring Boot가
PostgreSQL을 자동 시작합니다. 애플리케이션 debug와 hot reload가 쉽습니다.

이미 DB를 직접 실행했다면 Spring Boot는 실행 중인 service를 감지해 연결 정보만
사용합니다.

### 방식 B: PostgreSQL만 Compose로 실행

```bash
docker compose up -d postgres
./gradlew bootRun
```

DB log와 lifecycle을 명시적으로 관리하고 싶을 때 사용합니다.

### 방식 C: 애플리케이션까지 전부 컨테이너로 실행

`app` service는 기본 개발 흐름과 충돌하지 않도록 `full` profile에 있습니다.

```bash
./scripts/compose-local.sh up --build
```

종료:

```bash
./scripts/compose-local.sh down
```

Dockerfile은 Java 25로 빌드하고 Spring Boot layered jar를 분리한 뒤, JRE image에서
UID/GID `10001`의 non-root 사용자로 실행합니다. 이 구성은 로컬의 production-like
검증용이며 AWS 배포 방식이나 운영 secret 주입 방식을 결정하지 않습니다.

로컬 Oracle OpenJDK와 컨테이너의 Eclipse Temurin이 달라도 괜찮습니다. 두 환경은
Java 25라는 실행 계약을 공유하며, Docker image는 host architecture에 맞는 variant를
자동으로 받습니다.

Compose 문법과 환경변수 치환만 검증하려면 다음 명령을 사용합니다.

```bash
docker compose config --quiet
```

## 13. 빌드와 테스트

| 명령 | 목적 |
| --- | --- |
| `./gradlew compileJava` | main source 컴파일 |
| `./gradlew test` | Testcontainers 통합 테스트 |
| `./gradlew clean check` | CI와 동일한 전체 quality gate |
| `./gradlew bootRun` | 로컬 애플리케이션 실행 |
| `./gradlew bootJar` | 실행 가능한 jar 생성 |
| `./gradlew bootTestRun` | 테스트용 PostgreSQL과 함께 애플리케이션 실행 |

현재 smoke test는 다음을 검증합니다.

- Spring context가 PostgreSQL 18.6에 연결되어 기동되는지
- Flyway와 JPA 설정이 충돌하지 않는지
- health endpoint가 인증 없이 `UP`을 반환하는지
- SPA용 CSRF token endpoint가 token을 발급하는지

### 13.1 JVM과 CI 확인

`Launcher JVM`과 실제 Gradle 실행 JVM은 다를 수 있습니다. `./gradlew --version`에서
커밋된 Daemon criteria에 따라 실제 실행 JVM이 Java 25인지 확인합니다. IntelliJ에서는
Gradle JVM을 `Project SDK (openjdk-25)`로 명시합니다.

GitHub Actions는 `.java-version`을 읽어 Temurin 25를 설치하고
`./gradlew clean check --no-daemon`을 실행합니다. Daemon criteria는 vendor를
지정하지 않았으므로 CI의 Temurin 25와 로컬의 Oracle OpenJDK 25를 모두 허용합니다.

## 14. Codex와 Claude Code

- Codex와 AGENTS.md를 지원하는 에이전트는 저장소 루트의 `AGENTS.md`를 읽습니다.
- Claude Code는 `CLAUDE.md`를 읽고, 첫 줄의 `@AGENTS.md` import로 같은 규칙을
  불러옵니다.
- 두 에이전트 모두 `backend` 저장소 루트에서 시작합니다.
- 개인별 지시는 커밋하지 않는 `CLAUDE.local.md` 등에 둘 수 있습니다.
- 환경변수, 실제 `.env`, OAuth secret을 에이전트 대화나 commit에 붙이지 않습니다.

에이전트 규칙에는 build/test 명령, package 경계, Flyway, CSRF, CORS, React/FastAPI
계약, 문서 갱신 조건이 들어 있습니다. 규칙을 바꾸면 `AGENTS.md`를 먼저 수정하고
중복 문서를 만들지 않습니다.

## 15. 문제 해결

### Gradle이 다른 Java로 실행됨

```bash
./gradlew --version
./gradlew javaToolchains
```

Launcher JVM, Daemon JVM criteria, toolchain을 구분해서 확인합니다. 실제 build
Daemon과 toolchain은 25여야 합니다. IntelliJ의 Project SDK와 Gradle JVM을 모두
25로 설정하고 다음 순서로 다시 연결합니다.

```bash
./gradlew --stop
./gradlew clean check
```

그 뒤 IntelliJ에서 **Reload All Gradle Projects**를 실행합니다. `org.gradle.java.home`
개인 경로를 저장소 `gradle.properties`에 추가해서 해결하지 않습니다.

### Mac은 ARM64, Windows는 AMD64라서 실행이 다름

Java source와 Gradle 설정은 그대로 공유합니다. 각 팀원이 자기 OS/CPU용 JDK 25와
Docker Desktop을 설치하면 됩니다. 문제가 생기면 `java -version`, `uname -m`
(Windows는 `$env:PROCESSOR_ARCHITECTURE`), `docker info`의 architecture를 확인합니다.
native library를 새로 도입할 때만 해당 library와 Docker image가 두 architecture를
모두 지원하는지 별도로 검증합니다.

### Docker daemon 연결 실패

Docker Desktop을 실행한 뒤 `docker info`가 성공하는지 확인합니다. 회사 VPN이나
보안 소프트웨어가 Docker socket 또는 Docker Hub 연결을 막는지도 확인합니다.

### 5432 또는 8080 port 충돌

`.env`에서 호스트 port를 변경합니다.

```dotenv
POSTGRES_PORT=55432
SERVER_PORT=18080
```

OAuth callback port도 바뀌므로 Google/Kakao 콘솔과 성공 URL을 같은 값으로
수정해야 합니다.

### Testcontainers가 시작되지 않음

`docker info`와 `docker compose ps`를 먼저 확인합니다. Testcontainers는
`postgres:18.6-alpine`을 처음 실행할 때 image를 내려받으므로 네트워크 접근도
필요합니다.

### OAuth redirect URI 오류

공급자 콘솔과 실제 요청의 scheme, host, port, path를 글자 단위로 비교합니다.
기본 callback은 `/login/oauth2/code/{registrationId}`입니다.

### Kakao `invalid_client`

REST API key를 client ID에 넣었는지, client secret 기능을 활성화했는지,
재발급 후 `.env`를 갱신했는지 확인합니다.

### API 요청이 CORS로 차단됨

브라우저 개발 도구의 Origin 값을 확인하고 그 정확한 origin을
`APP_CORS_ALLOWED_ORIGINS`에 추가합니다. Backend를 재시작해야 반영됩니다.

### 변경 요청이 403 CSRF 오류를 반환함

먼저 `/api/v1/auth/csrf`를 `credentials: "include"`로 호출한 뒤 응답의
`headerName`과 `token`을 변경 요청에 넣습니다. 두 요청에서 동일한 session cookie가
전송되는지 확인하고, 발급받은 `XSRF-TOKEN` 쿠키도 함께 전송합니다.

## 16. 업데이트 원칙

- Spring Boot·Gradle patch: Dependabot PR에서 `clean check`와 Docker build를
  확인한 뒤 반영합니다.
- Java patch: CI와 로컬 JDK를 갱신하되 `.java-version` major는 유지합니다.
- Java 또는 Spring Boot minor/major: 지원 범위, plugin, starter 이름, migration
  가이드를 검토하는 별도 작업으로 진행합니다.
- PostgreSQL patch: release note와 Testcontainers를 확인합니다.
- PostgreSQL major: backup·restore rehearsal과 migration 계획 없이 image tag만
  바꾸지 않습니다.
- port, callback, 환경변수, Docker service가 바뀌면 이 문서와 `.env.example`을
  같은 PR에서 갱신합니다.

## 17. 최초 실행 완료 체크리스트

- [ ] IntelliJ Project SDK, Module SDK, Gradle JVM, Run JRE가 모두 JDK 25이다.
- [ ] Language level과 target bytecode가 25이고 preview가 꺼져 있다.
- [ ] Gradle distribution, build runner, test runner가 Wrapper/Gradle로 설정되어 있다.
- [ ] `./gradlew --version`이 Wrapper에 고정된 Gradle 버전과 Daemon JVM 25를 표시한다.
- [ ] `./gradlew javaToolchains`에서 Java 25 JDK를 찾는다.
- [ ] IntelliJ 자체 JBR은 변경하지 않았다.
- [ ] Docker daemon과 Compose 명령이 정상이다.
- [ ] `ffmpeg -version`과 `ffprobe -version`으로 FFmpeg 6 이상 및 해당 배포판의 ffprobe를 확인했다.
- [ ] `.env.example`을 `.env`로 복사했다.
- [ ] 요약과 발화 처리 기한을 양수로 설정했다.
- [ ] 실제 Google 값(기존 Kakao 연동을 별도로 사용할 때만 Kakao 값)을 `.env`에 넣고 Git 추적 대상이 아님을 확인했다.
- [ ] `./gradlew clean check`가 통과한다.
- [ ] `/actuator/health`가 `UP`이다.
- [ ] 사용하는 공급자의 callback URI가 해당 콘솔과 일치한다.
- [ ] React origin과 CORS 목록이 일치한다.
- [ ] `git status`에 `.env`, `.idea`, build 산출물이 나타나지 않는다.

## 18. 공식 참고 문서

- [Spring Boot 시스템 요구사항](https://docs.spring.io/spring-boot/system-requirements.html)
- [Spring Boot Docker Compose 지원](https://docs.spring.io/spring-boot/reference/features/dev-services.html)
- [Spring Boot Dockerfile 가이드](https://docs.spring.io/spring-boot/reference/packaging/container-images/dockerfiles.html)
- [Spring Security OAuth 2.0 Login](https://docs.spring.io/spring-security/reference/servlet/oauth2/login/)
- [Gradle Java 호환성](https://docs.gradle.org/current/userguide/compatibility.html)
- [Gradle Daemon JVM criteria](https://docs.gradle.org/current/userguide/gradle_daemon.html#sec:daemon_jvm_criteria)
- [IntelliJ IDEA 지원 Java 버전](https://www.jetbrains.com/help/idea/supported-java-versions.html)
- [IntelliJ IDEA Gradle 설정](https://www.jetbrains.com/help/idea/gradle-settings.html)
- [IntelliJ IDEA Gradle JVM 선택 순서](https://www.jetbrains.com/help/idea/gradle-jvm-selection.html)
- [PostgreSQL 버전 정책](https://www.postgresql.org/support/versioning/)
- [PostgreSQL Official Image의 PGDATA 안내](https://hub.docker.com/_/postgres/)
- [Google OpenID Connect](https://developers.google.com/identity/openid-connect/openid-connect)
- [Kakao Login REST API](https://developers.kakao.com/docs/en/kakaologin/rest-api)
- [Codex AGENTS.md 안내](https://learn.chatgpt.com/docs/agent-configuration/agents-md)
- [Claude Code memory와 CLAUDE.md](https://code.claude.com/docs/en/memory)
