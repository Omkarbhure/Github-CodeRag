# Deployment Guide: GitHub CodeRAG (Vercel + Hugging Face Spaces + Neon pgvector)

This guide deploys **GitHub CodeRAG** with **only 3 free services** — no credit card and no Qdrant Cloud account needed:

- **Frontend:** **Vercel** (Next.js App Router with same-origin `rewrites` proxy for `/api/*`, `/oauth2/*`, and `/login/oauth2/*`)
- **Backend:** **Hugging Face Spaces** (Spring Boot 3 Docker Space, free **2 vCPU / 16 GB RAM**, UID `1000`, `PORT=7860`)
- **Database + Vector Store:** **Neon PostgreSQL** with **`pgvector`** (relational data, full-text keyword search, AND 768-dim cosine vector search all in one DB!)
- **AI & Auth:** **Google Gemini API** + **GitHub OAuth App**

> **Why proxy through Vercel?** `frontend/src/middleware.ts` checks for the `coderag_token` cookie on the frontend domain. Proxying `/api/*`, `/oauth2/*`, and `/login/oauth2/*` via `frontend/next.config.mjs` keeps `coderag_token` as a **first-party cookie** on your Vercel domain (works in Safari, Firefox, Chrome, and Incognito — no redirect loop).

> **Switching back to Qdrant:** `QdrantVectorStoreService` is still included. Set `VECTOR_STORE_PROVIDER=qdrant` along with `QDRANT_URL` and `QDRANT_API_KEY` if you ever want to use Qdrant instead of `pgvector` (default is `pgvector`).

---

## 1. Production Architecture

```mermaid
graph TD
    User["End User Browser"]
    Vercel["Next.js Frontend\n(Vercel + Rewrites Proxy)"]
    HF["Spring Boot Backend\n(Hugging Face Docker Space\n2 vCPU / 16 GB RAM)"]
    Neon[("Neon PostgreSQL\n+ pgvector (768-dim HNSW)\n+ Full-Text tsvector GIN")]
    Gemini["Google Gemini AI\n(Embeddings + Flash Chat)"]
    GitHub["GitHub API / OAuth2\n(Authentication & Repo Sync)"]

    User -->|HTTPS + First-Party JWT Cookie| Vercel
    Vercel -->|"Rewrite /api/*, /oauth2/*, /login/oauth2/*"| HF
    HF -->|JDBC / Flyway V1-V7| Neon
    HF -->|REST API / Backoff & Quota| Gemini
    HF -->|REST API / Token Auth| GitHub
```

---

## 2. Generate a Fresh `JWT_SECRET`

Never reuse the sample default secret from `application.yml`. Generate a 64-char hex key:

```powershell
# Windows PowerShell
-join ((1..32) | ForEach-Object { '{0:x2}' -f (Get-Random -Maximum 256) })
```

```bash
# macOS / Linux
openssl rand -hex 32
```

---

## 3. Hugging Face Space Backend (`omkarb318/coderag-api`)

Direct backend URL format (lowercase, hyphens):
```text
https://<your-hf-username>-coderag-api.hf.space
```

### Secrets (Space → Settings → Variables and secrets → New secret)
| Secret Name | Value |
| :--- | :--- |
| `DATABASE_URL` | Your Neon **`DATABASE_URL_UNPOOLED`** connection string (from `.env.local` or Neon Console) |
| `JWT_SECRET` | Fresh 64-char hex key from Section 2 |
| `GEMINI_API_KEY` | From [aistudio.google.com](https://aistudio.google.com/) |
| `GITHUB_CLIENT_ID` | From Section 5 |
| `GITHUB_CLIENT_SECRET` | From Section 5 |
| `GITHUB_API_TOKEN` | *(Optional)* GitHub PAT to raise API limit from 60 to 5,000 req/hr |

### Variables (Space → Settings → Variables and secrets → New variable)
| Variable Name | Value |
| :--- | :--- |
| `PORT` | `7860` |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `framework` |
| `VECTOR_STORE_PROVIDER` | `pgvector` |
| `FRONTEND_URL` | `https://YOUR-APP.vercel.app` *(no trailing slash; update after Section 4)* |
| `ALLOWED_ORIGINS` | `https://YOUR-APP.vercel.app` *(no trailing slash)* |
| `COOKIE_SECURE` | `true` |
| `COOKIE_SAME_SITE` | `Lax` |
| `GITHUB_OAUTH_REDIRECT_URI` | `https://YOUR-APP.vercel.app/login/oauth2/code/github` |
| `EMBEDDING_MODEL` | `gemini-embedding-001` |
| `CHAT_MODEL` | `gemini-3.6-flash` |
| `GEMINI_DAILY_QUOTA` | `1500` |
| `GEMINI_QUOTA_ENABLED` | `true` |
| `JWT_EXPIRATION` | `604800` |
| `MAX_REPO_SIZE_MB` | `50` |

Verify once Space status is **Running**:
```text
GET https://<your-hf-username>-coderag-api.hf.space/api/health
```

---

## 4. Vercel Frontend

1. Go to [vercel.com](https://vercel.com/) → **Add New…** → **Project** → import `Omkarbhure/Github-CodeRag`.
2. Set:
   - **Framework Preset:** `Next.js`
   - **Root Directory:** `frontend`
3. Add these **2 Environment Variables** (leave `NEXT_PUBLIC_API_URL` unset):
   ```env
   BACKEND_URL=https://<your-hf-username>-coderag-api.hf.space
   NEXT_PUBLIC_API_PROXY=true
   ```
4. Click **Deploy** and copy your Vercel URL (e.g. `https://your-app.vercel.app`).
5. Update `FRONTEND_URL`, `ALLOWED_ORIGINS`, and `GITHUB_OAUTH_REDIRECT_URI` in Hugging Face Space Variables to match your exact Vercel URL.

---

## 5. GitHub OAuth App

1. Go to [GitHub OAuth Apps → New OAuth App](https://github.com/settings/applications/new):
   - **Application Name:** `GitHub CodeRAG`
   - **Homepage URL:** `https://your-app.vercel.app`
   - **Authorization Callback URL:** `https://your-app.vercel.app/login/oauth2/code/github`
2. Register, copy **Client ID**, generate a **Client Secret**, and save both as `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` in Hugging Face Space **Secrets**.

---

## 6. Notes & Free-Tier Gotchas

- **Visibility:** Keep the HF Space **Public** so Vercel's rewrite proxy can reach it without an HF Bearer token. Never commit `.env` or secrets into the Space repo — only put them in Space **Secrets**.
- **UID 1000 & Port 7860:** `backend/Dockerfile` runs as UID `1000` and exposes `7860`, matching HF Spaces requirements.
- **Sleep / Ephemeral Disk:** Free HF Spaces sleep after ~48 hours of inactivity, and `/app/data/repos` is cleared on restart/rebuild. Neon tables **and** `pgvector` embeddings persist safely; re-importing restores extracted files on disk for Monaco.

---

## 7. Production Smoke Test Checklist

- [ ] **Direct Health Probe:** `GET https://<hf-user>-coderag-api.hf.space/api/health` → HTTP `200`.
- [ ] **Proxied Health Probe:** `GET https://your-app.vercel.app/api/health` → HTTP `200`.
- [ ] **Flyway Migrations:** Confirm `V1` through `V7` applied in HF Space logs (`V7` enables `pgvector` + HNSW index).
- [ ] **Email/Password Auth:** Sign up and confirm `/dashboard` loads with no login loop.
- [ ] **GitHub OAuth:** Click "Continue with GitHub" and confirm redirect lands on `/dashboard`.
- [ ] **Import & Hybrid Search:** Import `https://github.com/octocat/Hello-World`, verify `COMPLETED`, then test Semantic Search, RAG Chat citations, and Monaco viewer.
