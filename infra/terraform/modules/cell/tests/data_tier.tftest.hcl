# OPS-055: plan-only checks of the data tier with mocked providers (no cloud account). Run: tofu test (in modules/cell).
mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "111111111111" }
  }
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{}" }
  }
  # Computed ARNs must look like ARNs: the provider validates them during plan.
  mock_resource "aws_kms_key" {
    defaults = { arn = "arn:aws:kms:ap-south-1:111111111111:key/mock" }
  }
  mock_resource "aws_db_instance" {
    defaults = { arn = "arn:aws:rds:ap-south-1:111111111111:db:mock" }
  }
  mock_resource "aws_s3_bucket" {
    defaults = { arn = "arn:aws:s3:::mock" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::111111111111:role/mock" }
  }
  mock_resource "aws_secretsmanager_secret" {
    defaults = { arn = "arn:aws:secretsmanager:ap-south-1:111111111111:secret:mock" }
  }
  mock_resource "aws_sns_topic" {
    defaults = { arn = "arn:aws:sns:ap-south-1:111111111111:mock" }
  }
  # pgbouncer tier and secret-access audit: the provider validates these shapes during plan.
  mock_resource "aws_lb" {
    defaults = { arn = "arn:aws:elasticloadbalancing:ap-south-1:111111111111:loadbalancer/net/mock/0123456789abcdef" }
  }
  mock_resource "aws_lb_target_group" {
    defaults = { arn = "arn:aws:elasticloadbalancing:ap-south-1:111111111111:targetgroup/mock/0123456789abcdef" }
  }
  mock_resource "aws_launch_template" {
    defaults = { id = "lt-0123456789abcdef0" }
  }
  mock_resource "aws_cloudwatch_log_group" {
    defaults = { arn = "arn:aws:logs:ap-south-1:111111111111:log-group:mock" }
  }
}

mock_provider "aws" {
  alias = "dr"
  mock_resource "aws_kms_replica_key" {
    defaults = { arn = "arn:aws:kms:ap-south-2:111111111111:key/mock" }
  }
  mock_resource "aws_s3_bucket" {
    defaults = { arn = "arn:aws:s3:::mock-dr" }
  }
}

variables {
  pgbouncer_ami_id = "ami-0123456789abcdef0"
  environment      = "prod"
  dns_zone         = "data.cells.nabd.internal"
  cell             = "in"
  country          = "IN"
  region           = "ap-south-1"
  dr_region        = "ap-south-2"
  azs              = ["ap-south-1a", "ap-south-1b", "ap-south-1c"]
}

run "in_cell_has_two_pgbouncers_a_direct_endpoint_and_three_databases" {
  command = plan
  # the mock would give both Route 53 records the same random fqdn; the assertions need them distinct
  override_resource {
    target = module.aws.aws_route53_record.pool
    values = { fqdn = "pool.data.cells.nabd.internal" }
  }
  override_resource {
    target = module.aws.aws_route53_record.db
    values = { fqdn = "db.data.cells.nabd.internal" }
  }
  assert {
    condition     = output.data_tier.pooler_instances == 2 && output.data_tier.pooler_port == 6432 && output.data_tier.prepared_statements
    error_message = "two PgBouncer instances on 6432 with prepared statements"
  }
  assert {
    condition     = output.data_tier.pooler_host != output.data_tier.direct_host && output.data_tier.direct_port == 5432
    error_message = "the relay's direct endpoint must differ from the pool"
  }
  assert {
    condition     = output.data_tier.server_pool_total + 30 <= output.data_tier.max_connections
    error_message = "pools plus the direct reserve must fit in max_connections"
  }
  assert {
    condition     = toset(keys(output.data_tier.databases)) == toset(["core", "comms", "edge"])
    error_message = "core, comms and edge databases"
  }
}

# The guards sit on a resource inside module "aws"; expect_failures can only name objects of the module under test, so these two
# runs plan the aws submodule itself with the same inputs as the file-level variables.
run "pool_larger_than_max_connections_is_refused" {
  command = plan
  module {
    source = "./aws"
  }
  variables {
    name                    = "nabd-in-prod"
    pgbouncer_ami_id        = "ami-0123456789abcdef0"
    pgbouncer_app_pool_size = 90
    tags                    = {}
    dns_zone                = "data.cells.nabd.internal"
    vpc_cidr                = "10.40.0.0/16"
    db_instance_class       = "db.t4g.medium"
    db_allocated_storage_gb = 50
    audit_lock_days         = 180
    pitr_lag_alarm_seconds  = 300
    valkey_node_type        = "cache.m7g.large"
    region                  = "ap-south-1"
    dr_region               = "ap-south-2"
    azs                     = ["ap-south-1a", "ap-south-1b", "ap-south-1c"]
  }
  expect_failures = [aws_launch_template.pooler]
}

run "empty_ami_is_refused" {
  command = plan
  module {
    source = "./aws"
  }
  variables {
    name                    = "nabd-in-prod"
    pgbouncer_ami_id        = ""
    tags                    = {}
    dns_zone                = "data.cells.nabd.internal"
    vpc_cidr                = "10.40.0.0/16"
    db_instance_class       = "db.t4g.medium"
    db_allocated_storage_gb = 50
    audit_lock_days         = 180
    pitr_lag_alarm_seconds  = 300
    valkey_node_type        = "cache.m7g.large"
    region                  = "ap-south-1"
    dr_region               = "ap-south-2"
    azs                     = ["ap-south-1a", "ap-south-1b", "ap-south-1c"]
  }
  expect_failures = [aws_launch_template.pooler]
}
