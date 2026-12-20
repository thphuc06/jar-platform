# API Contract

> Nguồn sự thật cuối cùng là file **OpenAPI** do `jars-api` sinh ra (springdoc), được commit ở `contracts/openapi/jars-api.yaml`. Từ file này sinh TypeScript client cho `web` (`openapi-typescript`). Tài liệu này là bản thiết kế và giải thích các quy ước.

## 1. Quy ước chung

| Chủ đề | Quy ước |
|---|---|
| Base path | `/api/v1` (CloudFront chuyển `/api/*` sang ALB) |
| Định dạng | JSON UTF-8, field `camelCase`; tiền là **string** dạng số thập phân (`"85000.00"`) kèm `currency`, tránh JS làm tròn số |
| Thời gian | ISO-8601 UTC (`2026-11-15T03:21:09Z`); tháng dạng `YYYY-MM` |
| Auth | `Authorization: Bearer <Cognito access token>` cho mọi endpoint trừ `/api/v1/health` |
| Lỗi | **RFC 9457 `application/problem+json`** |
| Phân trang | **Cursor (keyset)**: `?limit=50&cursor=<opaque>` → `{items, nextCursor}` |
| Idempotency | Header `Idempotency-Key` (UUID) **bắt buộc** với các POST làm thay đổi tiền |
| Versioning | Chỉ đổi `/v1` → `/v2` khi phá vỡ tương thích; thêm field optional thì không đổi |
| Correlation | Response có header `traceparent` (W3C). Nên log `traceId` |

### Ví dụ lỗi

```json
{
  "type": "https://jars.local/problems/insufficient-jar-balance",
  "title": "Số dư hũ không đủ",
  "status": 422,
  "detail": "Hũ PLAY còn 120000.00 VND, yêu cầu chi 200000.00 VND",
  "instance": "/api/v1/transactions",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "errors": [{ "field": "amount", "message": "vượt số dư" }]
}
```

| HTTP | Khi nào |
|---|---|
| 400 | JSON sai cú pháp, sai kiểu dữ liệu |
| 401 | Thiếu hoặc sai token |
| 403 | Chưa dùng ở MVP: API không kiểm tra scope, chỉ cần token hợp lệ và quyền sở hữu dữ liệu ([security.md §2](../02-architecture/security.md#2-phân-quyền-authorization)) |
| 404 | Không tồn tại **hoặc không thuộc user** (chống IDOR) |
| 409 | Xung đột đồng thời (version hoặc deadlock) còn lại sau khi đã retry tối đa 5 lần |
| 422 | Sai quy tắc nghiệp vụ (validation, số dư, Idempotency-Key bị dùng lại với request khác) |
| 429 | Vượt rate limit (có header `Retry-After`) |
| 503 | Phụ thuộc bên ngoài lỗi (Bedrock); circuit đang mở |

## 2. Endpoint

### Identity
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/me` | Thông tin user (tự tạo lazy ở lần gọi đầu) | 1 |
| PATCH | `/me` | Đổi `displayName`, `locale`, `ageBand` (`UNDER_25`, `AGE_25_34`, `AGE_35_44`, `AGE_45_54`, `AGE_55_PLUS`), `incomeSituation` (`REGULAR_SALARY`, `IRREGULAR_INCOME`, `NO_INCOME_YET`): chỉ các trường gửi lên mới đổi; mã sai là 422 kèm thông báo tiếng Việt. `GET /me` trả cả hai trường, `null` khi user chưa trả lời (user đăng ký trước hai câu hỏi này). Chúng là dữ kiện hồ sơ cho trợ lý, không thuộc điểm rủi ro ([ADR-0027](../04-adr/0027-advisor-product-catalog-and-profile.md)) | 1 |
| PUT | `/me/risk-profile` | Nộp 5 câu trả lời onboarding `{"answers":[2,3,2,2,1]}` (mỗi phần tử là chỉ số lựa chọn, thứ tự câu hỏi như UI) → `{score 0..100, riskLevel, assessedAt}`. Mỗi lần nộp thêm một dòng lịch sử; bảng điểm ở `RiskQuestionnaire` | 1 |
| GET | `/me/risk-profile` | Risk profile hiện tại (404 nếu chưa làm onboarding) | 1 |

### Ledger: hũ và giao dịch
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/jars` | Danh sách hũ + số dư | 1 |
| POST | `/jars` | Tạo hũ tùy chỉnh | 1 |
| PATCH | `/jars/{id}` | Đổi tên, `targetPct`. Tổng tỷ lệ các hũ đang dùng phải **≤ 100** (422 `allocation-exceeds-100`); phải bằng đúng 100 khi áp dụng một lần phân bổ thu nhập | 1 |
| DELETE | `/jars/{id}` | Archive (chỉ khi số dư = 0) | 1 |
| POST | `/jars/transfers` | Chuyển tiền giữa 2 hũ (**Idempotency-Key**); hũ nguồn phải đủ tiền | 1 |
| GET | `/categories` | Danh mục (mặc định của hệ thống + của user) | 1 |
| GET | `/transactions?limit&cursor&jarId&categoryId&type&from&to` | Money Inbox | 1 |
| POST | `/transactions` | Ghi thu/chi (**Idempotency-Key**). Chi bắt buộc có `jarId`; thu có thể không có `jarId` (chỉ ghi nhận thu nhập, chưa vào hũ). Trả `201 {transaction, jarBalances[]}` và header `Idempotency-Replayed: true` khi là bản phát lại | 1 |
| PATCH | `/transactions/{id}` | Đổi danh mục và/hoặc hũ của một khoản **chi** (đổi hũ sinh bút toán `ADJUST` trả tiền về hũ cũ và `SPEND` trừ hũ mới). Thu nhập chỉ đổi được danh mục; giao dịch chuyển hũ không sửa được | 1 |
| GET | `/balances/daily?days=30` | Chuỗi số dư theo ngày (biểu đồ) | 1 |

### Budgeting
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/budget/periods/{month}` | `{month}` dạng `YYYY-MM` (sai định dạng: 400). Kế hoạch và thực chi của **mọi hũ đang dùng** trong tháng, hũ chưa có dòng nào hiện với số 0: `{month, closed, planned, spent, jars[{jarId, code, name, planned, spent, remaining, closedAt}]}`. `planned` là tiền đã phân bổ vào hũ bằng `POST /budget/allocations` trong tháng đó; `spent` là chi tiêu trong tháng, cập nhật bất đồng bộ từ event nên có thể trễ vài trăm ms. `closed` là true khi mọi hũ đã khép sổ | 2 |
| POST | `/budget/allocation-suggestions` | Body `{amount}` (> 0, tối đa 2 chữ số thập phân; sai: 422). Trả `200 {amount, lines[{jarId, code, name, targetPct, sharePct, amount}], monthsOfHistory, historyWeight}`: chia `amount` cho các hũ đang dùng theo `targetPct`, điều chỉnh nhẹ theo chi tiêu thực tế 6 tháng gần nhất (quy tắc ở dưới). `sharePct` cộng đúng 100.00 và `amount` các dòng cộng đúng bằng số tiền nhập. Không ghi gì | 2 |
| POST | `/budget/allocations` | **Idempotency-Key bắt buộc** (thiếu hoặc sai định dạng: 400). Body `{amount, splits[{jarId, amount}], categoryId?, counterparty?, note?, occurredAt?, skip?}`. Ghi **một** khoản thu nhập qua ledger và chia vào các hũ (`LedgerApi.allocateIncome`: một giao dịch `INCOME` không gắn hũ + mỗi hũ một bút toán `ALLOCATE`, cùng một transaction), rồi ghi một dòng `allocation_decisions`. Trả `201 {decisionId, decision, transactionId, amount, month, splits[{jarId, amount, balance}]}` và `Idempotency-Replayed: true` khi là bản phát lại. `decision` là `ACCEPTED` nếu `splits` đúng bằng gợi ý hiện tại cho số tiền đó (hũ gợi ý 0 đồng có thể bỏ khỏi `splits`), ngược lại `EDITED`. `skip: true` (không kèm `splits`) chỉ ghi quyết định `SKIPPED`, không ghi giao dịch nào. Lỗi: 404 hũ không tồn tại **hoặc của người khác**; 422 `invalid-allocation` (không có `splits`, `skip` kèm `splits`), `allocation-sum-mismatch` (tổng các phần khác `amount`), hũ lặp lại, số tiền không dương, hũ đã archive; 422 `idempotency-key-reused` khi dùng lại key cho request khác (thứ tự `splits` và cách viết số như `1000` / `1000.00` không làm request khác đi); 409 khi va chạm đồng thời quá 5 lần | 2 |

**Quy tắc gợi ý phân bổ** (`AllocationPlanner`, port rút gọn từ `allocation.py` cũ): (1) bắt đầu từ `targetPct` của từng hũ (tổng không cần bằng 100, chuẩn hóa lại; không hũ nào có tỷ lệ thì chia đều); (2) nếu có lịch sử chi tiêu (số tháng trọn vẹn có chi trong 6 tháng trước tháng hiện tại, `monthsOfHistory`), trộn thêm tỷ lệ chi thực tế của từng hũ với trọng số `0.20 × min(tháng, 6) / 6` (`historyWeight`); hũ có `targetPct = 0` luôn giữ 0; (3) chuẩn hóa về đúng 100% và làm tròn tiền bằng **largest remainder** nên tổng các phần đúng bằng số tiền nhập. Bỏ so với bản cũ: suy luận "vai trò" của hũ từ tên, thác nước cố định (hóa đơn, 20% khẩn cấp, mục tiêu, sinh hoạt), thu nhập ước từ lịch sử, đề xuất chuyển tiền giữa hũ, độ tin cậy/forecast.

**Áp dụng phân bổ gồm hai bước, mỗi bước idempotent theo cùng một key:** ledger ghi tiền (idempotent theo `(user, key)`), rồi budgeting ghi `allocation_decisions` và cộng `planned_amount` đúng một lần (unique `(user, key)`). Hai bước không chung một transaction vì ledger tự retry khi va chạm optimistic lock. Nếu tiến trình chết giữa hai bước thì client gửi lại cùng request là hoàn tất được; `Idempotency-Replayed` là true chỉ khi quyết định đã được ghi từ trước.

### Goals
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET / POST | `/goals` | Danh sách / tạo mục tiêu | 1 |
| PATCH / DELETE | `/goals/{id}` | Sửa / archive | 1 |
| GET | `/goals/{id}/feasibility` | Khả thi? Cần tiết kiệm bao nhiêu mỗi tháng? | 2 |
| POST | `/goals/{id}/scenarios` | What-if `{monthlySavingDelta, incomeDelta, ...}` | 2 |
| GET | `/goals/{id}/roadmap` | Lộ trình theo giai đoạn. Cùng cấu trúc với `RoadmapResponse` của prototype hackathon nhưng tên field là **camelCase** (`roadmapContract`, không phải `roadmap_contract`), số tiền là số JSON thuần; kiểu của UI sinh từ OpenAPI | 2 |

### Insights và notification
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/dashboard?month=YYYY-MM` | Một request trả đủ: số dư, thu/chi tháng, chi theo danh mục, chi theo hũ, xu hướng 6 tháng | 1–2 |
| GET | `/anomalies?status&limit&cursor` | `{items, nextCursor}`, mới nhất trước; `status` = OPEN / CONFIRMED / EXPECTED / FALSE_POSITIVE | 2 |
| POST | `/anomalies/{id}/feedback` | `{label: CONFIRMED / EXPECTED / FALSE_POSITIVE}` (nhãn khác, kể cả OPEN, trả 422; cảnh báo của người khác trả 404) | 2 |
| GET | `/notifications?limit&cursor&unreadOnly` | `{items, nextCursor, unreadCount}`, mới nhất trước | 2 |
| POST | `/notifications/{id}/read` | Đánh dấu đã đọc | 2 |
| GET | `/notifications/stream` | **SSE** thông báo realtime. Gửi comment `: connected` khi mở, `: heartbeat` mỗi 15 s; header `Last-Event-ID` phát lại tối đa 100 thông báo mới hơn id đó | 2 |

### Imports
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| POST | `/imports` | `{fileName, jarId}` (đuôi `.csv`, `.tsv`, `.txt`; `jarId` bắt buộc: mọi khoản chi trừ vào hũ này, khoản thu không vào hũ nào, không gán danh mục) → 201 `{statementImport, upload: {url, method, headers, expiresAt, sameOrigin}}`. Client gửi tệp tới `upload.url`: **không** kèm token khi `sameOrigin=false` (presigned S3), kèm token khi `true` (local) | 2 ✅ |
| GET | `/imports` | 20 lần nhập gần nhất (không kèm danh sách lỗi) | 2 ✅ |
| GET | `/imports/{id}` | `status` (`AWAITING_UPLOAD`, `PROCESSING`, `COMPLETED`, `FAILED`), `totalRows`, `postedRows`, `skippedRows`, `failureReason`, `errors[]` (100 dòng lỗi đầu: `line`, `reason`). Client poll đến khi `COMPLETED`/`FAILED` | 2 ✅ |

Định dạng tệp (port từ `ingest_statement_vn` của bản hackathon, xem [hackathon-migration](../07-legacy/hackathon-migration.md)): một dòng tiêu đề, phân cách bằng dấu phẩy hoặc tab, UTF-8. Cột nhận diện không phân biệt hoa thường và dấu tiếng Việt: ngày (`date`, `transaction_date`, `ngay_giao_dich`...), số tiền có dấu (`amount`, `so_tien`) hoặc cặp ghi nợ/ghi có (`debit`/`credit`, `ghi_no`/`ghi_co`), nội dung (`description`, `memo`, `noi_dung`, `dien_giai`...), chiều tiền (`direction`, `type`). Ngày thử theo thứ tự `yyyy-MM-dd`, `dd/MM/yyyy`, `dd-MM-yyyy`, `MM/dd/yyyy`, `yyyy/MM/dd`. Số tiền đọc được `1.500.000`, `1,500,000`, `1.500.000,50`, `(45,000)`.

### Advisor (AI)
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| POST | `/chat/sessions` | `{title?}` → 201 phiên chat | 2 ✅ |
| GET | `/chat/sessions` | 30 phiên gần nhất, mới dùng trước | 2 ✅ |
| GET | `/chat/sessions/{id}/messages` | 100 tin nhắn gần nhất (`role` `USER`/`ASSISTANT`) | 2 ✅ |
| POST | `/chat/sessions/{id}/messages` | `{content}` (1–2000 ký tự) → **SSE** stream. Lỗi trả **trước** khi stream bắt đầu, dạng problem+json thường: 404 phiên không phải của user, 422 tin nhắn rỗng/quá dài, 429 `advisor-rate-limited` kèm `Retry-After` (mặc định 20 tin/giờ, 60 tin/ngày), 503 `advisor-unavailable` khi môi trường không có model (local) | 2 ✅ |

### Audit log
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/audit-log?action&entityType&limit&cursor` | Nhật ký thao tác của **chính người gọi**, mới nhất trước: `{items[{id, occurredAt, action, entityType, entityId, traceId, payload}], nextCursor}`. Người gọi lấy từ token nên không thể xem dòng của người khác; dòng của hệ thống (job khép sổ tháng) không thuộc về ai và không hiện. `action` là một trong `TRANSACTION_POSTED`, `JAR_TRANSFERRED`, `INCOME_ALLOCATED`, `TRANSACTION_RECATEGORIZED`, `JAR_CREATED`, `JAR_UPDATED`, `JAR_ARCHIVED`, `ALLOCATION_DECIDED`, `MONTH_CLOSED`, `GOAL_CREATED`, `GOAL_UPDATED`, `GOAL_ARCHIVED`, `PROFILE_UPDATED`, `RISK_PROFILE_SUBMITTED`, `IMPORT_CREATED`, `ANOMALY_FEEDBACK_GIVEN`; `entityType` là `TRANSACTION`, `JAR`, `GOAL`, `USER`, `RISK_ASSESSMENT`, `ALLOCATION_DECISION`, `STATEMENT_IMPORT`, `ANOMALY`. Giá trị lạ, `limit` ngoài 1–100 (mặc định 50) hay `cursor` sai: 400 problem+json; bộ lọc hợp lệ mà không khớp dòng nào: trang rỗng. `payload` là object nhỏ gồm id, số tiền dạng chuỗi và enum (khóa tùy `action`), không bao giờ có ghi chú, tên, email hay nội dung chat. Mỗi dòng được ghi cùng transaction với thay đổi nên không có dòng cho thao tác bị rollback hay request `Idempotency-Key` phát lại ([ADR-0025](../04-adr/0025-audit-log-aop-same-transaction.md)) | 3+ ✅ |

### Health và công cụ local
| Method | Path | Mô tả | Phase |
|---|---|---|---|
| GET | `/health` | **Công khai** (không cần token): `HealthResponse`, dùng cho smoke test qua CloudFront. Probe của ALB dùng `/actuator/health/readiness`, không phải endpoint này | 1 |
| POST | `/dev/token` | **Chỉ chạy local** (profile `local` với `jars.security.local-dev-tokens=true`): cấp access token giả cho một `sub` để dev không cần Cognito. Không có trên AWS. Nằm ngoài `/api/v1` | 1 |

## 3. Hợp đồng SSE

Dùng **`fetch` + ReadableStream** (ví dụ thư viện `@microsoft/fetch-event-source`). `EventSource` gốc của trình duyệt **không gửi được header `Authorization`** và chỉ hỗ trợ GET.

### Chat: `POST /chat/sessions/{id}/messages`

```
event: tool
data: {"name":"getMonthlyCashflow","status":"started"}

event: tool
data: {"name":"getMonthlyCashflow","status":"done"}

event: token
data: {"text":"Tháng 10 bạn chi "}

event: token
data: {"text":"nhiều nhất cho hũ PLAY..."}

event: replace
data: {"text":"Tôi không đưa ra khuyến nghị mua bán chứng khoán cụ thể..."}

event: done
data: {"messageId":"0193...","usage":{"inputTokens":812,"outputTokens":164},"disclaimer":"Thông tin mang tính tham khảo..."}
```

`tool` báo model đang tra dữ liệu (`getJars`, `getMonthlyCashflow`, `getGoals`, `getOpenAnomalies`, `getSpendingBehaviour` đọc dữ liệu của user, user lấy từ JWT; `listProducts`, `getProductDetails` đọc danh mục sản phẩm minh họa, giống nhau cho mọi user; tất cả chỉ đọc). `replace` chỉ xuất hiện khi guardrail đầu ra can thiệp: client thay toàn bộ phần đã hiện bằng `text`: câu trả lời đã che PII, hoặc thông điệp theo lý do chặn ([ADR-0023](../04-adr/0023-advisor-guardrail-and-rate-limit.md), [ADR-0026](../04-adr/0026-guardrail-input-pii-masking.md)). Tin nhắn của user và `title` phiên được guardrail che PII trước khi lưu (`{CREDIT_DEBIT_CARD_NUMBER}`, `{EMAIL}`, ...), nên `GET .../messages` trả lại bản đã che. Event `roadmap` của thiết kế ban đầu chưa cài. Nếu có lỗi giữa chừng: `event: error` với `data` là ProblemDetail, sau đó đóng stream. Client không tự kết nối lại (một lượt chat không idempotent).

### Thông báo: `GET /notifications/stream`

```
id: 0193b2...            ← client gửi lại qua header Last-Event-ID khi reconnect
event: notification
data: {"id":"0193b2...","type":"ANOMALY","severity":"HIGH","title":"Hũ PLAY tăng chi bất thường","refType":"ANOMALY","refId":"..."}

: heartbeat              ← comment line mỗi 15 s, giữ kết nối qua CloudFront/ALB
```

> **Khác bản hackathon:** bản cũ trộn text và metadata (`Trace:`, `Tools:`...) trong các dòng `data:`, rồi UI phải lọc theo prefix. Bản mới dùng **named events**, nên `useChat.ts` đã được viết lại ở Phase 2 WP4.

## 4. Idempotency

1. Client sinh `Idempotency-Key` (UUIDv4) **một lần cho mỗi ý định của người dùng**. Nếu bấm lại do mạng lỗi thì vẫn gửi **cùng key**.
2. Server, **trong cùng transaction với nghiệp vụ**: `INSERT idempotency_keys (user_id, key, request_hash) ON CONFLICT DO NOTHING`.
   - Chèn được: tiếp tục xử lý nghiệp vụ.
   - Không chèn được (key đã có) và `request_hash` giống: trả response đã lưu. Nếu request trước chưa commit thì INSERT chờ khóa unique tới khi nó commit hoặc rollback.
   - Không chèn được và `request_hash` khác: trả 422.
3. Xử lý xong thì `UPDATE` dòng key với `status_code` + `response_body` rồi commit. Nghiệp vụ lỗi thì rollback cả dòng key, nên client gửi lại cùng key vẫn chạy được.
4. Key hết hạn sau 24 giờ (có job dọn dẹp).

> Thiết kế này thay cho bản trước dùng trạng thái `IN_PROGRESS` và mã 409 `request-in-progress`: vì INSERT nằm trong transaction nghiệp vụ nên request đồng thời tự xếp hàng trên unique index, không cần trạng thái trung gian.

## 5. Mapping màn hình UI → API (lịch sử, đã làm xong)

> **Đã hoàn thành ở Phase 1 (WP7).** `apps/web/src/api/*` gọi API qua client sinh từ OpenAPI, không còn Supabase. Bảng dưới là danh sách việc ban đầu khi chuyển UI của bản hackathon (`ius_financial_ui`, gọi thẳng Supabase) sang API mới; cột "Hook / lời gọi hiện tại" là của bản cũ. Giữ lại làm tài liệu tham chiếu.

| Màn hình (file) | Hook / lời gọi hiện tại | API mới |
|---|---|---|
| Login (`pages/Login.tsx`) | `InitiateAuth USER_PASSWORD_AUTH` + client secret | Amplify Auth `signInWithRedirect` (managed login + PKCE) |
| Signup (`pages/Signup.tsx`) | **Giả** (`setTimeout`) | Managed login sign-up, rồi gọi `GET /me` |
| Onboarding (`pages/Onboarding.tsx`) | Không lưu | 7 câu hỏi: `PATCH /me` (độ tuổi, thu nhập) rồi `PUT /me/risk-profile` (5 câu rủi ro) |
| Profile (`pages/Profile.tsx`) | State local | `GET/PATCH /me` (cả độ tuổi và thu nhập, hiện "Chưa cung cấp" với user cũ), `GET /me/risk-profile` |
| Dashboard (`pages/Index.tsx`) | `useLatestBalance`, `useMonthlyFlow`, `useSpendingByCategory`, `useTransactions` | `GET /dashboard?month=` + `GET /transactions?limit=5` |
| Money Inbox (`pages/MoneyInbox.tsx`) | `useTransactions`, `useCategories` | `GET /transactions`, `GET /categories`, `PATCH /transactions/{id}` |
| Transfer (`pages/Transfer.tsx`) | `useInsertTransaction`, `useJars` | `POST /transactions` hoặc `POST /jars/transfers` |
| Budget Jars (`pages/BudgetJars.tsx`) | `useJars`, `useAddJar`, `useUpdateJarAllocation`, `useDeleteJar`, `useJarSpending`, `useJarMonthlyTrend`, `useLatestBalance` | `GET/POST/PATCH/DELETE /jars`, `GET /budget/periods/{month}`, `GET /dashboard` |
| Goal Planner (`pages/GoalPlanner.tsx`) + `components/roadmap/*` (đang dùng mock) | `useGoals`, `useAddGoal`, `useDeleteGoal`, `useBalanceHistory`, `mock-roadmap.ts` | `/goals/*`, `/goals/{id}/roadmap`, `/balances/daily` |
| Alerts (`pages/Alerts.tsx`) | `useNotifications`, `useDismissNotification` | `/notifications`, `/notifications/stream`, `/anomalies/{id}/feedback` |
| AI Chat (`pages/AIChat.tsx`, `FloatingChat.tsx`) | `POST {CHAT_STREAM_URL}` + `POST {STOCK_AGENT_URL}/ask` | `/chat/sessions/*` (một endpoint; câu hỏi mua bán cổ phiếu bị guardrail từ chối, ADR-0024) |
| `lib/api.ts` | **Không file nào dùng** | Xóa; thay bằng client sinh từ OpenAPI |
| `lib/supabase.ts`, `hooks/useSupabaseData.ts` | Supabase client | Xóa sau khi chuyển xong |
