# CAPSTONE Backend

쓰던 공부 노트를 연결해 두면 과목 사이에서 이어지는 내용을 찾아 원문 근거와 함께 알려 주는 서비스, **CAPSTONE**의 백엔드입니다. 서비스는 [capsnote.art](https://capsnote.art)에서 쓸 수 있고, 제품 소개는 [조직 프로필](https://github.com/CAUCapstoneDesignPipeline)에 있습니다.

이 서버는 Spring Boot REST API입니다. 로그인과 노트 저장을 맡고, 바깥에서 들어오는 노트를 받아들이며, 노트 분석을 작업으로 만들어 별도 AI 서버에 맡긴 뒤 돌아온 결과를 검증해서 저장합니다. 웹 앱은 이 서버하고만 통신하며 AI 서버는 외부에 열려 있지 않습니다.

## 주요 기능

| 기능 | 설명 |
| --- | --- |
| 사용자 인증 | Google OAuth 로그인, JWT 인증, refresh 세션 갱신과 기기별 로그아웃 |
| 주제·노트 | 하위 주제를 둘 수 있는 주제 트리, 노트 생성·수정·이동·삭제, 제목·본문 검색 |
| 노트 연결 | Markdown 폴더와 Notion에서 읽어 온 노트를 읽기 전용으로 저장하고, 다시 연결할 때 바뀐 것만 반영 |
| 파일 변환 | PDF와 필기 사진을 검증해 비공개로 저장하고, 변환한 초안을 사용자가 확인한 뒤 노트로 확정 |
| 분석 작업 | 분석 요청을 작업으로 쌓고, 워커가 노트 묶음을 AI 서버에 보내 받은 결과를 검증해 저장 |
| 추천 | 새 결론과 비슷한 개념 추천의 조회, 이해함·알고 있던 내용·이해가 안 됨 답 기록 |
| 전에 배운 내용 | 지금 노트의 키워드를 다른 과목의 예전 노트가 설명한 문장과 이어 주는 조회. LLM을 부르지 않음 |
| 그래프 | 주제 단계별 개념 그래프와, 답한 추천을 주제 사이의 연결로 보는 그래프 |
| 챗봇 중계 | 추천 카드에 대한 질문을 AI 서버로 넘기고 답을 SSE로 전달 |
| MCP 서버 | Claude에서 노트를 읽고 쓰는 도구와 OAuth 동의 화면용 API |
| 내보내기·탈퇴 | 직접 쓴 노트를 Markdown 묶음으로 내려받기, 계정과 모든 자료 삭제 |
| 개발자 도구 | 분석 작업의 단계별 기록 조회, 기능별로 꺼짐·개발자 계정만·전체를 고르는 플래그 |

## 설계의 핵심

- **사용자별 데이터 분리**: 모든 조회와 변경은 로그인한 사용자의 자료로 한정합니다. 남의 노트 id로 요청하면 없는 노트와 똑같이 404로 답합니다.
- **동시 편집 보호**: 요청 version과 JPA 낙관적 잠금을 함께 써서 오래된 저장 요청을 거절하고 최신 내용을 돌려줍니다.
- **PostgreSQL만으로 돌리는 작업 큐**: 분석 작업은 테이블에 쌓고 워커가 `FOR UPDATE SKIP LOCKED`로 하나씩 가져갑니다. 가져간 작업에는 임대 시간을 걸고 주기적으로 연장하며, 서버가 중간에 죽어 연장이 끊기면 그 작업을 다시 가져갈 수 있게 됩니다. Redis나 메시지 브로커는 두지 않았습니다.
- **분석 중에 노트가 바뀌면**: 진행 중이던 분석을 버리고 최신 본문으로 다시 분석합니다. 오래된 본문에서 나온 결과가 저장되지 않습니다.
- **AI 응답을 그대로 믿지 않음**: 응답의 형식과 참조 id를 검사하고, 근거 문장은 응답이 가리킨 위치를 원문에서 다시 잘라 글자 단위로 비교합니다. 하나라도 다르면 그 분석 전체를 실패로 처리합니다.
- **추천은 관계 단위로 관리**: 추천의 주인은 분석 작업이 아니라 두 노트 사이의 관계입니다. 다시 분석해도 같은 관계면 같은 추천으로 알아보고, 결론 문장이 같은 추천은 하나로 묶어 답도 한 번만 받습니다.
- **AI 서버가 꺼져도 노트는 동작**: 편집, 검색, 이미 받은 추천과 그래프 조회는 그대로 됩니다. 분석 요청과 챗봇만 사용할 수 없다고 답하고 작업을 만들지 않습니다.
- **세션 관리**: refresh 토큰은 해시로 저장하고 쓸 때마다 교체합니다. 이미 쓴 토큰이 다시 오면 그 세션을 폐기합니다.
- **연결한 노트는 읽기 전용**: 정본이 바깥에 있는 노트는 본문 수정과 이동을 막아, 양쪽에서 고쳐 생기는 충돌을 만들지 않습니다.
- **MCP 권한 분리**: 읽기와 쓰기 권한을 나눠 쓰기는 사용자가 동의 화면에서 따로 허용해야 합니다. 노트와 주제 삭제는 MCP로 할 수 없습니다.

## 기술 스택

| 영역 | 기술 |
| --- | --- |
| 언어·프레임워크 | Java 21 · Spring Boot 4.1.1 · Spring MVC |
| 인증 | Spring Security · OAuth 2.0 / OpenID Connect · JWT |
| 데이터 | PostgreSQL 16 · Spring Data JPA · Flyway |
| AI 연동 | 내부 HTTP(JSON Schema 검증) · SSE · Spring AI MCP 서버 |
| 파일 처리 | Apache PDFBox |
| API 문서 | OpenAPI · Swagger UI |
| 테스트·빌드 | JUnit · MockMvc · Testcontainers · Gradle |
| 배포 | Docker · GitHub Actions · Google Cloud(Compute Engine, Cloud SQL) · Terraform |

## 코드와 검증

도메인별 패키지 안에서 Controller·Service·Repository의 책임을 나눕니다. 업무 트랜잭션은 Service에서 관리하고 AI 호출은 긴 DB 트랜잭션에 묶지 않습니다. DB 변경은 Flyway 마이그레이션으로 추적합니다.

통합 테스트는 H2 대신 Testcontainers의 실제 PostgreSQL에서 돌립니다. 사용자 격리, 동시 저장·이동, 삭제 롤백, 작업 임대와 AI 꺼짐 동작을 여기서 확인합니다. [서버 재시작 시나리오](src/test/java/com/example/capstone/BasicApiAcceptanceIntegrationTest.java)에서는 저장 데이터와 유효한 로그인 세션이 복원되는지 봅니다.

GitHub 릴리즈를 게시하면 GitHub Actions가 이미지를 만들어 Google Cloud의 앱 서버에 배포하고, 이전 릴리즈로 되돌릴 수도 있습니다. 배포 도구와 인프라 정의는 [capstone_deploy](https://github.com/CAUCapstoneDesignPipeline/capstone_deploy) 저장소에 있습니다.

## 관련 자료

- [백엔드 코드](src/main/java/com/example/capstone/)
- [DB 마이그레이션](src/main/resources/db/migration/)
- [웹 앱](https://github.com/CAUCapstoneDesignPipeline/capstone_code_FE) · [AI 서버](https://github.com/CAUCapstoneDesignPipeline/capstone_code_AI)
- API 계약(OpenAPI)과 설계 문서는 팀의 비공개 저장소 `capstone_docs`에서 관리합니다.
