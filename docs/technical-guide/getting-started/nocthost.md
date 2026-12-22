---
title: 1.5 Install with NoctHost
desc: "Deploy self-hosted Penpot in one click on an hourly Linux VPS with NoctHost (Docker Compose, PostgreSQL 16, Valkey 8, persistent asset storage)."
---

# Install with NoctHost

You can deploy a self-hosted Penpot instance on an hourly Linux VPS using the one-click [Penpot deployment on NoctHost](https://nocthost.com/apps/penpot).

## What is included

- Official `penpotapp/frontend`, `penpotapp/backend`, and `penpotapp/exporter` Docker containers
- Dedicated PostgreSQL 16 and Valkey 8 containers with persistent Docker volumes (`penpot-postgres` and `penpot-assets`)
- Locally generated `PENPOT_SECRET_KEY` and database password stored in `/opt/nocthost/penpot/.env`
- Bound to `127.0.0.1:9001` by default for SSH tunnel access until you configure an HTTPS reverse proxy

## Access your instance

Open an SSH tunnel to port `9001`:

```bash
ssh -N -L 9001:127.0.0.1:9001 root@YOUR_SERVER_IP
```

Visit `http://localhost:9001` to register your first workspace account. When exposing Penpot on a public domain behind Caddy or Nginx, update `PENPOT_PUBLIC_URI` in `/opt/nocthost/penpot/.env` and run `docker compose up -d`.
