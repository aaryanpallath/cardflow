# cardflow — Card Authorization API on Kubernetes
Tech: Kotlin, Spring Boot, PostgreSQL, Kubernetes, Terraform, Jenkins, Docker, GitHub Actions, Testcontainers
- Built a Kotlin/Spring Boot card authorization REST API on PostgreSQL with credit holds, reversals, idempotency keys and role-based API keys; row locking approved exactly 100 of 300 simultaneous $10 purchases on a $1,000 card.
- Deployed it to a Kubernetes cluster with Terraform and a Jenkins pipeline (tests, Docker build, deploy); readiness probes and a preStop delay cut failed requests during rolling restarts under load from 26.7% to 0 of 7,387.
