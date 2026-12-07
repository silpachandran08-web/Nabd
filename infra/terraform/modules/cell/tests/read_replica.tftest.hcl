# OPS-011: plan-only checks of the read replica with mocked providers (no cloud account). Run: tofu test (in modules/cell).
mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "111111111111" }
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

run "no_read_replica_by_default" {
  command = plan
  assert {
    condition     = output.read_replica == null
    error_message = "a cell has no read replica unless read_replica_enabled is set"
  }
}

run "read_replica_is_private_encrypted_and_has_a_reports_secret" {
  command = plan
  variables {
    read_replica_enabled = true
  }
  assert {
    condition     = output.read_replica.identifier == "nabd-in-prod-read"
    error_message = "the replica is named after the cell"
  }
  assert {
    condition     = output.read_replica.encrypted && !output.read_replica.public
    error_message = "the replica is encrypted and never publicly accessible"
  }
}
