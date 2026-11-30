# OPS-011: where the API's app.datasource.replica.url points and which secret holds nabd_reports (identifiers only, no secrets).
output "read_replica" {
  value = var.read_replica_enabled ? {
    identifier     = aws_db_instance.read_replica[0].identifier
    endpoint       = aws_db_instance.read_replica[0].address
    port           = aws_db_instance.read_replica[0].port
    reports_secret = aws_secretsmanager_secret.reports[0].arn
    encrypted      = aws_db_instance.read_replica[0].storage_encrypted
    public         = aws_db_instance.read_replica[0].publicly_accessible
  } : null
}
