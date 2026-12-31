terraform {
  required_version = ">= 1.6"
  required_providers {
    kubernetes = {
      source  = "hashicorp/kubernetes"
      version = ">= 2.30"
    }
    random = {
      source  = "hashicorp/random"
      version = ">= 3.6"
    }
  }
}

provider "kubernetes" {
  config_path    = pathexpand(var.kubeconfig)
  config_context = var.kube_context
}

locals {
  app_labels = { app = "cardflow-api" }
  db_labels  = { app = "cardflow-db" }
}

resource "kubernetes_namespace_v1" "cardflow" {
  metadata {
    name = var.namespace
  }
}

# Generated at apply time and kept only in Terraform state and the cluster: no credentials in source control.
resource "random_password" "db" {
  length  = 32
  special = false
}

resource "kubernetes_secret_v1" "db" {
  metadata {
    name      = "cardflow-db"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  data = {
    username = "cardflow"
    password = random_password.db.result
  }
}

resource "random_password" "api_key" {
  for_each = toset(["issuer", "merchant"])
  length   = 40
  special  = false
}

resource "kubernetes_secret_v1" "api_keys" {
  metadata {
    name      = "cardflow-api-keys"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  data = {
    issuer   = random_password.api_key["issuer"].result
    merchant = random_password.api_key["merchant"].result
  }
}

# ---------------------------------------------------------------- PostgreSQL

resource "kubernetes_service_v1" "db" {
  metadata {
    name      = "cardflow-db"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  spec {
    selector   = local.db_labels
    cluster_ip = "None"
    port {
      port = 5432
    }
  }
}

resource "kubernetes_stateful_set_v1" "db" {
  metadata {
    name      = "cardflow-db"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  spec {
    service_name = kubernetes_service_v1.db.metadata[0].name
    replicas     = 1
    selector {
      match_labels = local.db_labels
    }
    template {
      metadata {
        labels = local.db_labels
      }
      spec {
        container {
          name  = "postgres"
          image = "postgres:17-alpine"
          port {
            container_port = 5432
          }
          env {
            name  = "POSTGRES_DB"
            value = "cardflow"
          }
          env {
            name = "POSTGRES_USER"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.db.metadata[0].name
                key  = "username"
              }
            }
          }
          env {
            name = "POSTGRES_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.db.metadata[0].name
                key  = "password"
              }
            }
          }
          env {
            name  = "PGDATA"
            value = "/var/lib/postgresql/data/pgdata"
          }
          readiness_probe {
            exec {
              command = ["pg_isready", "-U", "cardflow", "-d", "cardflow"]
            }
            period_seconds = 5
          }
          resources {
            requests = { cpu = "250m", memory = "256Mi" }
            limits   = { memory = "512Mi" }
          }
          volume_mount {
            name       = "data"
            mount_path = "/var/lib/postgresql/data"
          }
        }
      }
    }
    volume_claim_template {
      metadata {
        name = "data"
      }
      spec {
        access_modes = ["ReadWriteOnce"]
        resources {
          requests = { storage = "1Gi" }
        }
      }
    }
  }
  wait_for_rollout = true
}

# ---------------------------------------------------------------- API

resource "kubernetes_deployment_v1" "api" {
  metadata {
    name      = "cardflow-api"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
    labels    = local.app_labels
  }
  spec {
    replicas = var.replicas
    selector {
      match_labels = local.app_labels
    }
    strategy {
      type = "RollingUpdate"
      rolling_update {
        # Hardened: never drop below the desired replica count during a rollout.
        max_unavailable = var.readiness_probe ? "0" : "25%"
        max_surge       = var.readiness_probe ? "1" : "25%"
      }
    }
    template {
      metadata {
        labels = local.app_labels
      }
      spec {
        termination_grace_period_seconds = 30
        topology_spread_constraint {
          max_skew           = 1
          topology_key       = "kubernetes.io/hostname"
          when_unsatisfiable = "ScheduleAnyway"
          label_selector {
            match_labels = local.app_labels
          }
        }
        container {
          name              = "api"
          image             = var.image
          image_pull_policy = "IfNotPresent"
          port {
            container_port = 8080
          }
          env {
            name  = "DB_URL"
            value = "jdbc:postgresql://${kubernetes_service_v1.db.metadata[0].name}:5432/cardflow"
          }
          env {
            name = "DB_USER"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.db.metadata[0].name
                key  = "username"
              }
            }
          }
          env {
            name = "DB_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.db.metadata[0].name
                key  = "password"
              }
            }
          }
          env {
            name = "ISSUER_API_KEY"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.api_keys.metadata[0].name
                key  = "issuer"
              }
            }
          }
          env {
            name = "MERCHANT_API_KEY"
            value_from {
              secret_key_ref {
                name = kubernetes_secret_v1.api_keys.metadata[0].name
                key  = "merchant"
              }
            }
          }
          env {
            name  = "APP_VERSION"
            value = var.app_version
          }
          env {
            name  = "SERVER_SHUTDOWN"
            value = var.graceful_shutdown ? "graceful" : "immediate"
          }

          dynamic "startup_probe" {
            for_each = var.readiness_probe ? [1] : []
            content {
              http_get {
                path = "/actuator/health/liveness"
                port = 8080
              }
              period_seconds    = 2
              failure_threshold = 60
            }
          }
          dynamic "readiness_probe" {
            for_each = var.readiness_probe ? [1] : []
            content {
              http_get {
                path = "/actuator/health/readiness"
                port = 8080
              }
              period_seconds    = 2
              failure_threshold = 1
            }
          }
          dynamic "liveness_probe" {
            for_each = var.readiness_probe ? [1] : []
            content {
              http_get {
                path = "/actuator/health/liveness"
                port = 8080
              }
              period_seconds    = 10
              failure_threshold = 3
            }
          }
          # Keep serving for a few seconds after SIGTERM is scheduled, while kube-proxy on every
          # node removes this pod from the Service endpoints; only then does the JVM start shutting down.
          dynamic "lifecycle" {
            for_each = var.prestop_delay_seconds > 0 ? [1] : []
            content {
              pre_stop {
                exec {
                  command = ["sh", "-c", "sleep ${var.prestop_delay_seconds}"]
                }
              }
            }
          }
          resources {
            requests = { cpu = "250m", memory = "384Mi" }
            limits   = { memory = "768Mi" }
          }
        }
      }
    }
  }
  wait_for_rollout = true
  timeouts {
    create = "5m"
    update = "5m"
  }
  depends_on = [kubernetes_stateful_set_v1.db]
}

resource "kubernetes_service_v1" "api" {
  metadata {
    name      = "cardflow-api"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  spec {
    type     = "NodePort"
    selector = local.app_labels
    port {
      port        = 80
      target_port = 8080
      node_port   = var.node_port
    }
  }
}

resource "kubernetes_pod_disruption_budget_v1" "api" {
  metadata {
    name      = "cardflow-api"
    namespace = kubernetes_namespace_v1.cardflow.metadata[0].name
  }
  spec {
    min_available = var.replicas - 1
    selector {
      match_labels = local.app_labels
    }
  }
}
