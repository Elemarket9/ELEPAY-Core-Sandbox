# ELEPAY-Core Sandbox (Hosted VPS Guide)

> **SANDBOX ONLY — NEVER USE WITH REAL MONEY.**
> This repository (`Elemarket9/ELEPAY-Core-Sandbox`) is a hosted sandbox copy of `Elemarket9/ELEPAY-Core` running simulated payment rails and sandbox-only username/password accounts.

## Quick Launch on Your VPS

This stack is pre-configured to coexist safely with existing services (such as `elepay-ipn`):
- **Postgres 18** and **Redis 7** stay on an isolated internal Docker network (no host ports exposed).
- **ELEPAY-Core Sandbox** binds only to `127.0.0.1:8081` (configurable via `ELEPAY_SANDBOX_PORT`).

### 1. Clone & Generate `.env.sandbox`

```bash
git clone https://github.com/Elemarket9/ELEPAY-Core-Sandbox.git
cd ELEPAY-Core-Sandbox
cp .env.sandbox.example .env.sandbox
chmod 600 .env.sandbox
```

Edit `.env.sandbox` and set `ELEPAY_PUBLIC_BASE_URL` / `ELEPAY_CORS_ALLOWED_ORIGINS` to your sandbox domain, plus generated secrets. Create a dedicated `ELEPAY_AUTH_JWT_SECRET` for this sandbox; never reuse a production key. Public tester mode denies the legacy dev-token and raw simulation endpoints.

```bash
# Quick secret generator:
sed -i "s|CHANGE_ME_SANDBOX_DB_PASSWORD|$(openssl rand -hex 20)|" .env.sandbox
sed -i "s|CHANGE_ME_SANDBOX_REDIS_PASSWORD|$(openssl rand -hex 20)|" .env.sandbox
sed -i "s|CHANGE_ME_SANDBOX_JWT_SECRET_32_BYTES_MIN|$(openssl rand -hex 32)|" .env.sandbox
sed -i "s|CHANGE_ME_SANDBOX_SIGNING_SECRET_32_BYTES_MIN|$(openssl rand -hex 32)|" .env.sandbox
sed -i "s|CHANGE_ME_BASE64_32_BYTES|$(openssl rand -base64 32)|" .env.sandbox
sed -i "s|CHANGE_ME_BASE64_64_BYTES|$(openssl rand -base64 64 | tr -d '\n')|" .env.sandbox
sed -i "s|CHANGE_ME_SANDBOX_USSD_SECRET|$(openssl rand -hex 16)|" .env.sandbox
```

### 2. Start the Sandbox Stack

```bash
docker compose --env-file .env.sandbox -f deploy/docker-compose.sandbox-vps.yml up -d --build
```

Verify health:

```bash
docker compose -f deploy/docker-compose.sandbox-vps.yml ps
curl -fsS http://127.0.0.1:8081/actuator/health
```

### 3. Put Nginx + HTTPS in Front

Create `/etc/nginx/sites-available/elepay-sandbox.conf` (replace `sandbox.yourdomain.com`), then run `certbot --nginx -d sandbox.yourdomain.com`:

```nginx
server {
    listen 80;
    server_name sandbox.yourdomain.com;

    location / {
        proxy_pass http://127.0.0.1:8081;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 60s;
    }
}
```

### 4. Syncing Future Updates from `ELEPAY-Core`

```bash
git remote add upstream https://github.com/Elemarket9/ELEPAY-Core.git 2>/dev/null || true
git fetch upstream
git merge upstream/main
git push origin main
```
