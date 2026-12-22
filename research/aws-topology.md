# AWS Deployment Topology & Cost Evaluation (Through Jan 31)

> **Research Ticket:** `PriyamJaiswal/wdaxz#7` — Evaluate AWS deployment topology and cost through Jan 31  
> **Horizon:** ~6 weeks (~41 days / ~984 hours, Dec 22, 2026 – Jan 31, 2027; `~1.35` billing months)  
> **Region Baseline:** `ap-south-1` (Mumbai, lowest latency for IST graders; `us-east-1` noted for comparison)  
> **Workload:** Single Java 21 + Spring Boot 4.1.4 deployable + PostgreSQL 16 + Redis 7; 50k orders/day steady-state; grader burst of **100 riders / 300 orders in 2 min**; persistent SSE (`GET /api/orders/:id/track`) over HTTPS.

## Recommendation

**Use Option 1A: Single EC2 `t4g.medium` (ARM64 Graviton2, 2 vCPU, 4 GiB RAM) running Docker Compose (`app`, `postgres:16`, `redis:7`, `caddy:2`).**

- **Why it wins:**
  1. **Lowest cost with real headroom:** ~$30–$31 total for 6 weeks in `ap-south-1` (~$22–$24/mo), ~3.5x cheaper than ECS Fargate + RDS + ElastiCache + ALB (~$110–$156) and ~40% cheaper than x86 `t3.medium`.
  2. **Cleanest SSE support:** Caddy `flush_interval -1` disables proxy buffering completely and has no 120s hard request cap. Paired with a 15–30s SSE heartbeat comment (`: keepalive\n\n`), long-lived streams stay open reliably.
  3. **Fastest 5-day setup:** One EC2 instance, one Compose file, one Caddyfile, automatic TLS, `restart: unless-stopped`, and Elastic IP. No VPC subnet/NAT/ALB/ECR plumbing during a crunch.
  4. **Safe memory headroom:** 4 GiB RAM comfortably fits Spring Boot 4 JVM (`-Xmx1536m`–`-Xmx2048m`), PostgreSQL 16 (`shared_buffers=256MB`), Redis 7 (`maxmemory 256mb`), Caddy, and OS without OOM risk during the 100-rider burst.
- **Runner-up:** **AWS Lightsail 4 GB Linux bundle** (`$24/mo` flat, ~$32.50 for 6 weeks) if you prefer all-in-one billing (static IPv4 + 80 GB SSD + data transfer bundled) over EC2 IAM/SSM integration.
- **Explicitly avoid:** **AWS App Runner** (disqualified by its hard **120-second total HTTP request timeout** on SSE streams).

---

## Side-by-Side Comparison (~6 Weeks / ~984 Hours, `ap-south-1`)

| Criterion | **1A. EC2 `t4g.medium` + Compose + Caddy** *(Recommended)* | **1B. EC2 `t4g.small` + Compose + Caddy** | **2. Lightsail 4 GB Linux + Compose + Caddy** | **3. ECS Fargate + RDS + Valkey + ALB** | **4. App Runner + RDS + Valkey** |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Compute / RAM** | 2 vCPU, **4 GiB** (ARM64) | 2 vCPU, **2 GiB** (ARM64) | 2 vCPU, **4 GiB** | Fargate `1 vCPU / 2 GB` + RDS `1 GiB` + Valkey `0.5 GiB` | 1 vCPU / 2 GB + RDS `1 GiB` + Valkey `0.5 GiB` |
| **6-Week Est. Cost** *(before credits/tax)* | **~$30–$31** | ~$19–$20 | **~$32.50** | **~$110–$156** *(higher w/ NAT GW)* | **~$65–$100+** |
| **Setup Speed (5-day crunch)** | **Fast (1–2 hrs)** | Fast (1–2 hrs) | **Fast (1–2 hrs)** | Slow (0.5–1+ day) | Medium (VPC connector + IAM) |
| **SSE Streaming Compatibility** | **Excellent** (`flush_interval -1`, no 120s cap) | Excellent | **Excellent** (`flush_interval -1`, no 120s cap) | **Good** (ALB idle timeout configurable 1–4000s; default 60s) | **Broken** (hard **120s** total request timeout) |
| **TLS / HTTPS** | Caddy Auto-HTTPS (Let's Encrypt / ZeroSSL) | Caddy Auto-HTTPS | Caddy Auto-HTTPS | ACM + ALB (free cert) | Managed TLS |
| **Secrets Management** | SSM Parameter Store Standard (**Free**) or `.env` (chmod 600) | Same | `.env` or AWS CLI/SSM via IAM user | SSM / Secrets Manager (`$0.40/secret/mo`) | SSM / Secrets Manager |
| **Memory & DB Conn Headroom** | **Good** — 4 GiB RAM; PG `max_connections` tunable (default 100) | **Tight** — JVM + PG + Redis compete in 2 GiB | **Good** — 4 GiB RAM; PG default 100 | RDS `db.t4g.micro` = 1 GiB RAM, `~85` max connections | Same RDS constraint |
| **Backup & Restart Reliability** | `restart: unless-stopped` + nightly `pg_dump` cron (optional S3) | Same | Same + cheap Lightsail snapshots | Managed RDS automated backups + ECS auto-healing | Managed RDS backups |
| **Burstable CPU Risk** | T4g Unlimited mode (`$0.04/vCPU-hr` surplus) | Higher burst exhaustion risk | Fixed bundle; predictable billing | Fargate dedicated; RDS/Valkey burstable | Provisioned/active billing |

---

## Verified Cost Breakdown (6 Weeks ≈ 984 Hours)

### Option 1A — EC2 `t4g.medium` (`ap-south-1`, ARM64 Graviton2)
- **Compute:** `$0.0224/hr × 984 hr = $22.04` (`~$16.35/mo`). By comparison, `us-east-1` `t4g.medium` is `$0.0336/hr`, and `ap-south-1` x86 `t3.medium` is `$0.0448/hr` (~$44.08 for 6 weeks).
- **EBS `gp3` (30 GB):** `~$0.08–$0.09/GB-mo × 30 × 1.35 ≈ $3.24–$3.70` (includes baseline 3,000 IOPS and 125 MB/s throughput free).
- **Public IPv4 (Elastic IP):** `$0.005/hr × 984 hr = $4.92` (`~$3.65/mo`).
- **SSM Parameter Store (Standard):** `$0.00` (free up to 10,000 standard parameters).
- **Total:** **~$30.20–$30.66 USD** (plus minimal egress; tax excluded).
- *Note:* If using `t4g.small` (2 GiB, `$0.0112/hr` in `ap-south-1`), compute drops to `$11.02` (~$19–$20 total), but running JVM + Postgres + Redis + Caddy inside 2 GiB leaves little safety margin against OOM during load spikes.

### Option 2 — AWS Lightsail Linux 4 GB Bundle
- **Flat Rate:** `$24/mo` (2 vCPU, 4 GB RAM, 80 GB SSD, static IPv4 + dual-stack networking, data transfer quota included; Asia-Pacific regions have reduced transfer quotas vs. US regions, still ample for this workload).
- **6 Weeks (hourly prorated to monthly cap):** `$24 × 1.35 ≈ $32.40 USD`.
- **Lightsail Container Service caveat:** Nano is `$7/mo` (0.25 vCPU, 512 MB), Micro `$10/mo` (0.25 vCPU, 1 GB), Small `$15/mo` (0.5 vCPU, 1 GB) per node with 500 GB transfer pooled — too small per node once you add a database and Redis, and its managed TLS endpoint lacks explicit Caddy-style `flush_interval -1` control.

### Option 3 — ECS Fargate + RDS PostgreSQL + ElastiCache (Valkey) + ALB (`ap-south-1`)
- **Fargate ARM64 (`1 vCPU, 2 GB`):** `~$0.034/vCPU-hr + 2 × $0.0037/GB-hr ≈ $0.0414/hr × 984 ≈ $40.74`. (20 GB ephemeral storage included.)
- **RDS PostgreSQL `db.t4g.micro` Single-AZ:** `$0.021/hr × 984 = $20.66` (`us-east-1`: `$0.016/hr`) + 20 GB gp3 `~$2.90`.
- **ElastiCache for Valkey `cache.t4g.micro`:** `~$0.0128/hr × 984 = $12.60` (20% cheaper than legacy Redis OSS node pricing of `$0.0160/hr`).
- **ALB:** Base `~$0.024–$0.025/hr × 984 ≈ $24.00` + LCU (`~$1–$2` low load; billed on max of new conns/s, active conns/min [3,000/LCU], GB/hr, rule evals/s).
- **Public IPv4 charges:** `$0.005/hr × 984 = $4.92` **per IP** (2+ AZs for ALB = `~$9.84`).
- **Optional NAT Gateway:** If placing Fargate tasks in private subnets, add ~$44+ for 6 weeks.
- **Total:** **~$111–$156 USD** (excluding Secrets Manager at `$0.40/secret/mo` and tax).

### Option 4 — AWS App Runner + RDS + ElastiCache (Valkey)
- Billed on warm provisioned memory (GB-hr) + active compute (vCPU-hr + GB-hr) plus RDS (`~$23.56`) and Valkey (`~$12.60`).
- VPC Connector itself has no base monthly fee (uses AWS Hyperplane ENIs), though underlying VPC/NAT data charges still apply.
- **Disqualified for this architecture** regardless of cost because of the **120-second hard total HTTP request timeout**.

---

## AWS Free Tier Caveats (Important as of 2025–2026)

- **New accounts created on or after July 15, 2025** use the **credit-based AWS Free Tier**: `$100` on sign-up + up to `$100` extra via hands-on activities (up to `$200` total). On a Paid plan, remaining credits apply for up to **12 months**; on a Free Account Plan, the plan ends after **6 months** or when credits run out (and blocks some services). That easily covers the full ~$31 EC2 cost through Jan 31!
- **Legacy accounts created before July 15, 2025** follow the traditional 12-month fixed allowance (`750 hr/mo` `t2.micro`/`t3.micro` EC2, `750 hr/mo` public IPv4 on EC2, `750 hr/mo` Single-AZ `db.t2.micro`/`db.t3.micro` RDS).
- **EC2 `t4g` note:** `t4g` instances run in **Unlimited mode** by default; if CPU credit balance is exhausted under sustained load, surplus credits cost `$0.04/vCPU-hr` (`t3` is `$0.05/vCPU-hr`). Monitor `CPUCreditBalance` in CloudWatch.

---

## Key Technical Deep-Dives

### 1. SSE Streaming & Proxy Timeouts
- **Caddy (EC2 / Lightsail):** Inside `reverse_proxy`, set `flush_interval -1` to disable response buffering and flush every SSE chunk immediately. If enabling `encode gzip zstd`, exclude `text/event-stream` responses so compression does not buffer events.
- **ALB (ECS Fargate):** Default idle timeout is **60 seconds**, configurable from **1 to 4,000 seconds**. Long-lived SSE streams also count toward the **Active Connections** LCU dimension (3,000 concurrent/min per LCU).
- **App Runner:** Hard **120-second total request timeout** covering request body read through full response write — forcibly disconnects any persistent SSE stream after 2 minutes.
- **Application-level heartbeat (required on all options):** Emit an SSE comment line (`: heartbeat\n\n`) every **15–30 seconds** so NATs, corporate proxies, browsers, and load balancers never treat the socket as dead.

### 2. TLS / HTTPS & Domain Gotcha (`nip.io` / `sslip.io`)
- Caddy provisions and renews TLS certificates automatically via Let's Encrypt or ZeroSSL when given a domain name.
- **Rate-limit caveat:** Let's Encrypt's default limit is **50 certificates per registered domain per week** (rolling 168-hour window). Public wildcard DNS services (`nip.io`, `sslip.io`) share one registered domain across all users and rely on custom rate-limit increases that can still be exhausted during spikes.
  - **Best:** Point a custom domain/subdomain (`A` record) you control to the EC2 Elastic IP.
  - **Fallback:** Use `sslip.io` or `nip.io` (switch between them if one hits a Let's Encrypt rate limit, or fall back to ZeroSSL issuer in Caddy).

### 3. Memory & Connection Headroom (Spring Boot 4 + Virtual Threads + HikariCP)
- With **Java 21 virtual threads** (`spring.threads.virtual.enabled=true`), concurrent SSE connections are cheap in memory — they do **not** require a dedicated platform thread or a database connection while idle.
- **Critical pool rule:** Never hold a JDBC connection open while streaming SSE. Release the DB transaction immediately before subscribing to Redis Pub/Sub / emitting SSE events.
- **Recommended `t4g.medium` (4 GiB) budget:**
  - Spring Boot 4 JVM: `-Xms512m -Xmx1536m` (leaves room for metaspace, off-heap, Netty/Tomcat buffers, virtual thread stacks)
  - PostgreSQL 16: `shared_buffers=256MB`, `work_mem=4MB`, `max_connections=100`
  - Redis 7: `maxmemory 256mb` (`appendonly yes` or snapshot)
  - HikariCP: `maximum-pool-size=20` (plenty for 300 orders / 2 min = ~2.5 orders/s average, even under 20x burst spikes)
  - Caddy + Docker + Linux OS: ~500–700 MB remaining headroom
- **RDS `db.t4g.micro` comparison:** Default `max_connections` is `LEAST(DBInstanceClassMemory/9531392, 5000)` — roughly **~85 connections** after OS/RDS overhead on a 1 GiB instance.

### 4. Secrets, Reliability & Backups (EC2 + Compose)
- **Secrets:** Attach an IAM Instance Profile with read-only access to **SSM Parameter Store** (Standard tier, free) — or for maximum speed in the 5-day crunch, inject a root-owned `.env` (`chmod 600`) kept strictly out of git.
- **Auto-restart:** Set `restart: unless-stopped` on all Compose services and enable Docker on boot (`systemctl enable docker`).
- **Backups:** Add a daily cron `pg_dump | gzip` backup (local volume + optional S3 bucket copy) so data survives accidental container recreation.
- **ARM64 build note:** Build the Docker image for `linux/arm64` (or multi-arch via `docker buildx`) since `t4g.medium` is Graviton2 ARM64. Official `eclipse-temurin:21-jre`, `postgres:16`, `redis:7`, and `caddy:2` images all ship native `linux/arm64` manifests.

---

## Primary Sources

- [AWS EC2 On-Demand Pricing](https://aws.amazon.com/ec2/pricing/on-demand/) & [EC2 T3/T4g Burstable Performance Instances](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/burstable-credits-baseline-concepts.html)
- [AWS Public IPv4 Address Pricing ($0.005/hr)](https://aws.amazon.com/vpc/pricing/)
- [Amazon EBS Pricing (`gp3` baseline 3,000 IOPS / 125 MB/s)](https://aws.amazon.com/ebs/pricing/)
- [Amazon Lightsail Pricing (Bundles & Container Services)](https://aws.amazon.com/lightsail/pricing/)
- [AWS Free Tier (Credit-based model, July 15, 2025+ & legacy 12-month tier)](https://aws.amazon.com/free/)
- [AWS App Runner Service Quotas (120s request timeout)](https://docs.aws.amazon.com/apprunner/latest/dg/quotas.html) & [VPC Connector](https://docs.aws.amazon.com/apprunner/latest/dg/network-vpc.html)
- [Elastic Load Balancing (ALB) Idle Timeout (1–4,000s, default 60s)](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/application-load-balancers.html#connection-idle-timeout) & [ALB Pricing](https://aws.amazon.com/elasticloadbalancing/pricing/)
- [AWS Fargate Pricing](https://aws.amazon.com/fargate/pricing/)
- [Amazon RDS for PostgreSQL Pricing](https://aws.amazon.com/rds/postgresql/pricing/) & [`max_connections` Formula](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/CHAP_Limits.html#RDS_Limits.MaxConnections)
- [Amazon ElastiCache Pricing (Valkey)](https://aws.amazon.com/elasticache/pricing/)
- [AWS Systems Manager Parameter Store Pricing](https://aws.amazon.com/systems-manager/pricing/) & [AWS Secrets Manager Pricing](https://aws.amazon.com/secrets-manager/pricing/)
- [Caddy `reverse_proxy` Directive (`flush_interval -1`)](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy) & [Automatic HTTPS](https://caddyserver.com/docs/automatic-https)
- [Let's Encrypt Rate Limits](https://letsencrypt.org/docs/rate-limits/)
