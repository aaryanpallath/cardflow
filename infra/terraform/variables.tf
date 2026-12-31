variable "kubeconfig" {
  type    = string
  default = "~/.kube/config"
}

variable "kube_context" {
  description = "kubectl context to deploy into (kind names it kind-<cluster>)."
  type        = string
  default     = "kind-cardflow"
}

variable "namespace" {
  type    = string
  default = "cardflow"
}

variable "image" {
  type    = string
  default = "cardflow-api:v1"
}

variable "app_version" {
  description = "Reported by GET /api/version; changing it rolls the Deployment."
  type        = string
  default     = "v1"
}

variable "replicas" {
  type    = number
  default = 3
  validation {
    condition     = var.replicas >= 2
    error_message = "Use at least 2 replicas so a rollout or node drain never takes the API down."
  }
}

variable "node_port" {
  type    = number
  default = 30080
}

# Rollout-safety switches, compared in scripts/rollout_experiment.py.

variable "readiness_probe" {
  description = "Startup/readiness/liveness probes plus a maxUnavailable=0 rollout."
  type        = bool
  default     = true
}

variable "prestop_delay_seconds" {
  description = "Seconds a terminating pod keeps serving while endpoints are removed (0 disables)."
  type        = number
  default     = 5
}

variable "graceful_shutdown" {
  description = "Spring Boot drains in-flight requests on SIGTERM instead of dropping them."
  type        = bool
  default     = true
}
