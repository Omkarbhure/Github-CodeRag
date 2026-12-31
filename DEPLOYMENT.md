# Deployment Guide: GitHub CodeRAG (Option A — Vercel + Render + Neon/Supabase + Qdrant Cloud)

This guide deploys **GitHub CodeRAG** using a free/low-cost managed stack that avoids cross-domain cookie bugs and expiring free databases:

- **Frontend:** **Vercel** (Next.js App Router with same-origin `rewrites` proxy for `/api/*`, `/oauth2/*`, and `/login/oauth2/*`)
- **Backend:** **Render** (Spring Boot 3 Docker Web Service)
- **PostgreSQL 16:** **Neon** or **Supabase** (persistent free tier — unlike Render Free Postgres, which expires after 30 days)
- **Vector Database:** **Qdrant Cloud** (free 1GB cluster)
- **AI & Auth:** **Google Gemini API** + **GitHub OAuth App**

> **Why proxy through Vercel?** `frontend/src/middleware.ts` checks for the `coderag_token` cookie on the frontend domain. Because `vercel.app` and `onrender.com` are separate sites on the Public Suffix List, calling Render directly causes an infinite redirect loop to `/login`. Proxying `/api/*` and `/oauth2/*` via `frontend/next.config.mjs` keeps `coderag_token` as a **first-party cookie** on your Vercel domain (works in Safari, Firefox, Chrome, and Incognito).

---

## 1. Production Architecture

```mermaid
graph TD
    User["End User Browser"]
    Vercel["Next.js Frontend\n(Vercel + Rewrites Proxy)"]
    Render["Spring Boot Backend\n(Render Docker Web Service)"]
    Postgres[("PostgreSQL 16\n(Neon / Supabase Free Tier)")]
    Qdrant[("Qdrant Cloud\n(Free Tier Cluster: 1GB)")]
    Gemini["Google Gemini AI\n(Embeddings + Flash Chat)"]
    GitHub["GitHub API / OAuth2\n(Authentication & Repo Sync)"]

    User -->|HTTPS + First-Party JWT Cookie| Vercel
    Vercel -->|"Rewrite /api/*, /oauth2/*, /login/oauth2/*"| Render
    Render -->|JDBC / Flyway| Postgres
    Render -->|REST API / 768-dim Vectors| Qdrant
    Render -->|REST API / Backoff & Quota| Gemini
    Render -->|REST API / Token Auth| GitHub
```

---

## 2. Prerequisites & Security Prep

1. **Rotate the old Qdrant API key** if it was ever active (a JWT value previously appeared in `backend/.env.example` and has been replaced with a placeholder).
2. **Generate a fresh production `JWT_SECRET`** (256-bit hex):
   ```bash
   openssl rand -hex 32
   ```
   *(On Windows PowerShell without openssl:)*
   ```powershell
   -join ((1..32) | ForEach-Object { '{0:x2}' -f (Get-Random -Maximum 256) })
   ```
3. **Create free accounts:**
   - **Neon** ([neon.tech](https://neon.tech/)) or **Supabase** ([supabase.com](https://supabase.com/)) for PostgreSQL 16.
   - **Qdrant Cloud** ([cloud.qdrant.io](https://cloud.qdrant.io/)) for a 1GB vector cluster.
   - **Google AI Studio** ([aistudio.google.com](https://aistudio.google.com/)) for a Gemini API key.
   - **Render** ([render.com](https://render.com/)) for the backend Docker container.
   - **Vercel** ([vercel.com](https://vercel.com/)) for the frontend.

---

## 3. Step-by-Step Deployment

### Step A: Provision PostgreSQL 16 (Neon or Supabase)
1. Create a new PostgreSQL 16 project/database (e.g., `coderag`).
2. Copy the connection URI:
   - **Neon:** `postgresql://USER:PASSWORD@ep-xxx.region.aws.neon.tech/neondb?sslmode=require` (use the direct or pooled connection string — note that Flyway migrations work most reliably with the **direct/unpooled** connection URL on Neon).
   - **Supabase:** Use the **Session pooler** or **Direct** connection string (`postgresql://postgres.xxx:PASSWORD@aws-0-region.pooler.supabase.com:5432/postgres?sslmode=require`).
3. You do **not** need to prefix with `jdbc:` — `DatabaseConfig.java` automatically converts `postgres://` / `postgresql://` URIs and extracts the username/password.

---

### Step B: Provision Qdrant Cloud
1. Create a free cluster at [cloud.qdrant.io](https://cloud.qdrant.io/).
2. Copy both:
   - **Cluster URL** (e.g., `https://xyz-example.aws.cloud.qdrant.io:6333`)
   - **API Key** (generate one in cluster settings)

---

### Step C: Deploy Backend on Render (Docker)
1. In Render Dashboard, click **New +** → **Web Service** and connect your GitHub repo.
2. Configure the service:
   - **Name:** `coderag-api`
   - **Root Directory:** `backend`
   - **Runtime:** **Docker** (auto-detects `backend/Dockerfile`)
   - **Instance Type:** **Free** (or Starter for always-on + persistent disk)
3. Add the following **Environment Variables** (do **not** include trailing slashes on URLs):

| Variable Name | Required | Example / Recommended Value |
| :--- | :--- | :--- |
| `PORT` | Yes | `8081` |
| `SERVER_FORWARD_HEADERS_STRATEGY` | Yes | `framework` |
| `DATABASE_URL` | Yes | `postgresql://user:pass@host:5432/db?sslmode=require` |
| `JWT_SECRET` | Yes | `<fresh-64-char-hex-from-step-2>` |
| `JWT_EXPIRATION` | No | `604800` *(7 days)* |
| `FRONTEND_URL` | Yes | `https://your-app.vercel.app` *(update after Step D)* |
| `ALLOWED_ORIGINS` | Yes | `https://your-app.vercel.app` *(comma-separated if multiple, no trailing slash)* |
| `COOKIE_SECURE` | Yes | `true` |
| `COOKIE_SAME_SITE` | Yes | `Lax` *(first-party cookie via Vercel proxy)* |
| `GITHUB_CLIENT_ID` | Yes | `<from Step E>` |
| `GITHUB_CLIENT_SECRET` | Yes | `<from Step E>` |
| `GITHUB_OAUTH_REDIRECT_URI` | Yes | `https://your-app.vercel.app/login/oauth2/code/github` |
| `GITHUB_API_TOKEN` | Recommended | `ghp_...` *(raises GitHub API limit from 60 to 5,000 req/hr)* |
| `GEMINI_API_KEY` | Yes | `AIzaSy...` |
| `EMBEDDING_MODEL` | Yes | `gemini-embedding-001` |
| `CHAT_MODEL` | Yes | `gemini-3.6-flash` *(or any active Flash model available to your key)* |
| `GEMINI_DAILY_QUOTA` | No | `1500` |
| `GEMINI_QUOTA_ENABLED` | No | `true` |
| `QDRANT_URL` | Yes | `https://xyz-example.aws.cloud.qdrant.io:6333` |
| `QDRANT_API_KEY` | Yes | `<your-qdrant-cloud-api-key>` |
| `QDRANT_COLLECTION` | No | `code_chunks` |
| `MAX_REPO_SIZE_MB` | Recommended | `25` *(safer on Render Free 512MB RAM; default is `100`)* |
| `RATE_LIMIT_IMPORT_PER_HOUR` | No | `5` |
| `RATE_LIMIT_CHAT_PER_HOUR` | No | `30` |
| `RATE_LIMIT_INTELLIGENCE_PER_HOUR` | No | `15` |
| `INDEXING_CORE_POOL_SIZE` | No | `2` |
| `INDEXING_MAX_POOL_SIZE` | No | `3` |

4. Deploy and copy your Render backend URL (e.g., `https://coderag-api.onrender.com`).

> **Note:** On Render's Free tier, `DATABASE_URL` + `QDRANT_URL` persist across restarts, **but `/app/data/repos` is ephemeral**. If the backend restarts or sleeps, the Monaco code viewer (`GET /api/repositories/{id}/files/content`) returns `"File not found on disk"` until you re-import the repo. Upgrade to Render Starter + attach a Persistent Disk mounted at `/app/data/repos` if you want extracted files to survive restarts.

---

### Step D: Deploy Frontend on Vercel
1. In Vercel Dashboard, click **Add New…** → **Project** and import your GitHub repo.
2. Configure the project:
   - **Framework Preset:** Next.js
   - **Root Directory:** `frontend`
3. Add **Environment Variables** (these are read at **build time** by `next.config.mjs` and `src/lib/api.ts`):

| Variable Name | Value |
| :--- | :--- |
| `BACKEND_URL` | `https://coderag-api.onrender.com` *(no trailing slash)* |
| `NEXT_PUBLIC_API_PROXY` | `true` |

*(Leave `NEXT_PUBLIC_API_URL` unset. Supabase env vars are currently unused in `frontend/src/` and are not required.)*

4. Click **Deploy**. Copy your Vercel production URL (e.g., `https://your-app.vercel.app`).
5. Go back to **Render → Environment Variables** and make sure `FRONTEND_URL`, `ALLOWED_ORIGINS`, and `GITHUB_OAUTH_REDIRECT_URI` use your exact Vercel production URL, then redeploy Render if you changed them.

---

### Step E: Configure GitHub OAuth App
1. Go to [GitHub Settings → Developer Settings → OAuth Apps → New OAuth App](https://github.com/settings/applications/new).
2. **Application Name:** `GitHub CodeRAG`
3. **Homepage URL:** `https://your-app.vercel.app`
4. **Authorization Callback URL:**
   ```text
   https://your-app.vercel.app/login/oauth2/code/github
   ```
   *(Points to your **Vercel** domain because Vercel rewrites `/login/oauth2/*` to Render — keeping both the OAuth state cookie and `coderag_token` first-party.)*
5. Copy the **Client ID** and generate a **Client Secret**, then paste both into Render's `GITHUB_CLIENT_ID` and `GITHUB_CLIENT_SECRET` env vars.

---

## 4. Free-Tier Gotchas to Know

- **Render Free cold starts:** Idle services spin down after ~15 minutes and take ~30–60s to wake up on the first request. Wait for `GET https://coderag-api.onrender.com/api/health` if the first Vercel request times out during wake-up.
- **Vercel Hobby rewrite timeout:** Very slow synchronous Gemini calls with multiple 429 retries can hit Vercel's external rewrite timeout. If you see intermittent `504` responses only during heavy Gemini throttling, retry the prompt or use a lower-latency model / paid tier.
- **In-memory rate limiting & quota tracking:** `RateLimiterService` and `GeminiQuotaManager` reset whenever Render restarts or spins down.
- **RAM headroom on Render Free (512MB):** Setting `MAX_REPO_SIZE_MB=25` helps prevent OOM kills when extracting ZIP archives during indexing.

---

## 5. Production Smoke Test Checklist

- [ ] **Direct Backend Health Probe:** `GET https://coderag-api.onrender.com/api/health` → HTTP `200` `{ "status": "UP", ... }`.
- [ ] **Proxied Health Probe:** `GET https://your-app.vercel.app/api/health` → HTTP `200` (proves Vercel rewrite works).
- [ ] **Flyway Migrations:** Check Render logs confirming `V1` through `V6` applied on Neon/Supabase.
- [ ] **Email/Password Auth:** Sign up on `https://your-app.vercel.app/signup`, confirm `coderag_token` cookie is set on **your Vercel domain** with `HttpOnly`, `Secure`, `SameSite=Lax`, and `/dashboard` loads without redirecting back to `/login`.
- [ ] **GitHub OAuth:** Click "Continue with GitHub" on `/login`, complete auth, and confirm redirect lands on `https://your-app.vercel.app/dashboard`.
- [ ] **Async Repo Import:** Import a small public repo (e.g., `https://github.com/octocat/Hello-World`). Confirm `202 Accepted` and transitions `PENDING → DOWNLOADING → SCANNING → CHUNKING → EMBEDDING → COMPLETED`.
- [ ] **RAG Chat & Intelligence:** Test chat citations, Architecture Overview, Bug Investigation, and Monaco viewer line highlighting.
- [ ] **Rate Limiting:** Verify exceeding `RATE_LIMIT_IMPORT_PER_HOUR` returns `429 Too Many Requests` with a `Retry-After` header.
