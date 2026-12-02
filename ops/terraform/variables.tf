variable "region" {
  description = "AWS region for the cluster (e.g. eu-west-1)"
  type        = string
  default     = "eu-west-1"
}

variable "instance_type" {
  description = "EC2 instance type for each NexusDB node"
  type        = string
  default     = "t3.micro"
}

variable "key_name" {
  description = "Name of an existing EC2 key pair for SSH access"
  type        = string
}

variable "image" {
  description = "NexusDB node container image (built from the repo Dockerfile and pushed to the registry you pull from)"
  type        = string
  default     = "nexusdb/node:0.1.0"
}

variable "admin_cidr" {
  description = "CIDR allowed to reach SSH and the metrics ports (usually your own IP /32)"
  type        = string
}

variable "shard_count" {
  description = "Number of Raft shards"
  type        = number
  default     = 2
}

variable "replicas_per_shard" {
  description = "Raft members per shard (must be odd for quorum and at least 3)"
  type        = number
  default     = 3
}

variable "volume_size_gb" {
  description = "Size of each node's data volume"
  type        = number
  default     = 20
}

variable "tags" {
  description = "Common tags for all resources"
  type        = map(string)
  default = {
    project = "nexusdb"
  }
}
