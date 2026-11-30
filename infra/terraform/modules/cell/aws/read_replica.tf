# OPS-011: same-region streaming read replica of the cell Postgres. The API routes readOnly transactions to it only when
# app.datasource.replica.url is set (ReadReplicaConfig); safety reads (@PrimaryOnly) and a staff member's reads within 10 s of
# their own write stay on the primary, and reads fall back to the primary when lag passes 30 s (read-replica.rules.yml alerts).
# Same safety settings as the primary (check-terraform.py): private, encrypted with the phi key, Multi-AZ, 35-day backups.
resource "aws_db_instance" "read_replica" {
  count                               = var.read_replica_enabled ? 1 : 0
  identifier                          = "${var.name}-read"
  replicate_source_db                 = aws_db_instance.this.identifier # same region: the source is named by identifier
  instance_class                      = coalesce(var.read_replica_instance_class, var.db_instance_class)
  storage_type                        = "gp3"
  max_allocated_storage               = var.db_max_allocated_storage_gb
  multi_az                            = true
  publicly_accessible                 = false
  vpc_security_group_ids              = [aws_security_group.db.id]
  parameter_group_name                = aws_db_parameter_group.this.name # same max_connections, SCRAM and forced TLS
  storage_encrypted                   = true
  kms_key_id                          = aws_kms_key.root["phi"].arn
  backup_retention_period             = 35
  deletion_protection                 = true
  skip_final_snapshot                 = false
  final_snapshot_identifier           = "${var.name}-read-final"
  delete_automated_backups            = false
  iam_database_authentication_enabled = true
  auto_minor_version_upgrade          = true
  performance_insights_enabled        = true
  performance_insights_kms_key_id     = aws_kms_key.root["ops"].arn
  tags                                = merge(var.tags, { data_class = "phi", replica = "read" })
}

# nabd_reports is created by infra/db/bootstrap-roles.sql on the primary (LOGIN, NOBYPASSRLS, SELECT-only grants,
# statement_timeout 60 s) and replicates to the read replica with everything else. Its password is generated here and held in
# Secrets Manager (ops key) for the migrate job's reports_pw, like the satellite roles in data_tier_roles.tf.
resource "random_password" "reports" {
  count   = var.read_replica_enabled ? 1 : 0
  length  = 48
  special = false # goes into connection strings and userlist.txt unescaped
}

resource "aws_secretsmanager_secret" "reports" {
  count      = var.read_replica_enabled ? 1 : 0
  name       = "${var.name}/db/reports"
  kms_key_id = aws_kms_key.root["ops"].arn
  tags       = merge(var.tags, { data_class = "ops", db_role = "reports" })
}

resource "aws_secretsmanager_secret_version" "reports" {
  count         = var.read_replica_enabled ? 1 : 0
  secret_id     = aws_secretsmanager_secret.reports[0].id
  secret_string = random_password.reports[0].result
}
