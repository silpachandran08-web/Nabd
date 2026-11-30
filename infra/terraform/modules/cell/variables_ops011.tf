# OPS-011: same-region read replica for readOnly reads (reports, lists). Off by default: no cell has one until this is set.
variable "read_replica_enabled" {
  description = "Create a same-region streaming read replica of the cell Postgres and the nabd_reports credential for it."
  type        = bool
  default     = false
}

variable "read_replica_instance_class" {
  description = "Instance class of the read replica; null means the primary's db_instance_class."
  type        = string
  default     = null
}
