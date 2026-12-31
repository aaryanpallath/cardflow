output "api_url" {
  description = "Reachable from the host through the kind port mapping."
  value       = "http://localhost:${var.node_port}"
}

output "namespace" {
  value = kubernetes_namespace_v1.cardflow.metadata[0].name
}
