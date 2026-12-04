<div align="center">

<img src="docs/logo.svg" width="96" />

<h1>Halo Server</h1>

<p>Halo 앱과 관리자 대시보드의 API 서버<br/>소셜 · 채팅 · 커머스 · 멤버십</p>

<p>
<img src="https://img.shields.io/badge/Kotlin-2.4-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin 2.4" /> <img src="https://img.shields.io/badge/Ktor-3.6-087CFA?style=flat-square&logo=ktor&logoColor=white" alt="Ktor 3.6" /> <img src="https://img.shields.io/badge/PostgreSQL-17-4169E1?style=flat-square&logo=postgresql&logoColor=white" alt="PostgreSQL 17" /> <img src="https://img.shields.io/badge/License-Apache_2.0-0969da?style=flat-square" alt="License Apache 2.0" /> <a href="https://github.com/youuungh/halo-server/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/youuungh/halo-server/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
<br/>
<a href="https://api.haloapp.cc/swagger"><img src="docs/buttons/docs.svg" alt="API 문서" /></a>
<a href="https://haloapp.cc"><img src="docs/buttons/site.svg" alt="프로젝트 소개" /></a>
<a href="https://github.com/youuungh/halo-app"><img src="docs/buttons/app.svg" alt="Android 앱" /></a>
<a href="https://github.com/youuungh/hub-dashboard"><img src="docs/buttons/dashboard.svg" alt="관리자 대시보드" /></a>
</p>

</div>

## 구성

![서버 구성도](docs/architecture.svg)

## 기술 스택

| 영역 | 사용 |
|---|---|
| **서버** | Kotlin 2.4, Ktor 3.6 (Netty), Koin 4, Coroutines 1.11, JDK 21 |
| **DB** | Exposed 1.6, PostgreSQL 17, H2 (개발 · 테스트), Flyway 11, HikariCP 7 |
| **캐시 · 실시간** | Redis 7 (Lettuce), WebSocket |
| **인증** | JWT, BCrypt, Google · Kakao · Naver 토큰 검증 |
| **외부 연동** | 토스페이먼츠, FCM, Supabase Storage, Brevo, 배송 추적 API |
| **미디어** | TwelveMonkeys (WebP), ffmpeg |
| **문서 · 운영** | OpenAPI · Swagger UI, Prometheus, Docker Compose, Caddy |
| **테스트** | JUnit, MockK, Ktor Test Host |

## 구조

![기능 폴더 지도](docs/features.svg)

![요청이 지나가는 층](docs/layers.svg)

- 기능별 패키지 `features/<기능>/{presentation, domain, data}`, 공통은 `core/`
- presentation → domain → data 한 방향, 테이블은 `core/database/entities`
- 모든 응답은 `success` · `data` · `message` · `error` 봉투

## 주요 구현

#### 토큰 회전

- 리프레시 토큰은 해시만 저장하고, 쓸 때마다 새 토큰으로 교체
- 교체 후 60초가 지나 옛 토큰이 다시 쓰이면 탈취로 보고 그 세션을 끊음

#### 실시간

![채팅 실시간 전달](docs/realtime.svg)

- WebSocket 연결 하나로 채팅 · 알림을 전달하고, 같은 계정의 다른 기기도 바로 동기화
- 알림은 소켓으로 먼저 보내고, 연결이 없을 때만 FCM 푸시

#### 결제

- 토스페이먼츠 승인 · 취소에 멱등 키를 붙여 중복 승인 없음
- 결제 대기로 남은 주문은 주기적으로 토스에 조회해 완료 또는 자동 취소

#### 동시성 · 캐시

- 재고 · 포인트 · 쿠폰 차감은 행 잠금 뒤 처리해 동시 주문에도 중복 사용 없음
- 읽기 응답은 Redis에 캐시하고, Redis가 멈추면 캐시만 건너뛰고 DB로 응답

#### 페이지네이션

- 새 항목이 쌓이는 목록 19개는 커서로 이어 읽어 중복 · 누락 없음
- 나머지 페이지 번호 방식도 정렬 끝에 id를 붙여 페이지 사이 순서 고정

#### 미디어

- 서명 URL로 앱이 스토리지에 직접 올려 파일이 API 서버를 거치지 않음
- 이미지는 WebP · 썸네일로, 영상은 ffmpeg로 변환

#### 요청 제한 · 스케줄러

- 결제 · 로그인 · 업로드 등 경로별 요청 제한으로 남용 차단
- 만료 처리 · 정기 결제 · 정리 작업을 스케줄러로 주기 실행

## 실행

JDK 21 · Docker

1. `.env`에 키 입력
2. `docker compose up --build`

| 키 | 용도 |
|---|---|
| `JWT_SECRET` | 토큰 서명 |
| `DATABASE_URL` | DB 주소(기본 H2 파일) |
| `SUPABASE_URL` · `SUPABASE_SERVICE_ROLE_KEY` | 파일 저장소 |
| `BREVO_API_KEY` · `FROM_EMAIL` | 인증 코드 메일 |
| `GOOGLE_CLIENT_ID` · `KAKAO_APP_ID` | 간편로그인 검증 |

```bash
./gradlew test
```

## 라이선스

```
Copyright 2026 youuungh

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
