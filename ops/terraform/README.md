# NexusDB on AWS (Terraform)

One EC2 instance per Raft member (3 per shard, 2 shards by default). Each
instance runs the same node image as the local Compose stack
([../../compose.yaml](../../compose.yaml)); the difference is wiring:
Compose uses service names as hosts, Terraform renders the peers list
from private IPs into every instance's `user-data`.

## Files

- `versions.tf` — Terraform ≥ 1.5, AWS provider ≥ 5.0
- `variables.tf` — region, instance type, key pair, admin CIDR, shard
  count, replicas per shard, image, volume size
- `main.tf` — VPC/subnet/SG, one instance per node, `user_data` runs
  the node image with `ReplicatedServer` arguments
- `user-data.sh.tmpl` — installs Docker if needed, starts the container
- `outputs.tf` — per-node public/private IPs, gRPC and metrics URLs

## Run it

```sh
cd ops/terraform
terraform init
terraform fmt
terraform validate
terraform apply   # provision only when you intend to run a real cluster
```

Requires Docker installed on each instance (user_data does this on first
boot) and the node image available from your registry (`-var image=...`).

## Verification status

HCL files were written on a machine without Terraform installed
(`terraform` / `tofu` absent), so `terraform fmt` and `terraform
validate` were **not** run here. The HCL parses (checked with
`python-hcl2`; see the Phase 10 entry in the AI development log).
`terraform apply` has never been run and no AWS resources exist.
