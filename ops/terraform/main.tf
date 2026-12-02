# NexusDB on AWS: one EC2 instance per node, each running the node image
# (see ../../Dockerfile) directly. The local compose stack
# (../../compose.yaml) uses compose service names as hosts; here an
# internal Route 53 zone provides the same DNS-based wiring
# (shard-S-node-R.nexusdb.internal), so every instance's user_data is
# computed from static names only (no self-reference, no cycle).

locals {
  nodes = merge([
    for shard in range(var.shard_count) : {
      for replica in range(var.replicas_per_shard) : "shard-${shard}-node-${replica + 1}" => {
        id         = shard * var.replicas_per_shard + replica + 1
        shard      = shard
        replica    = replica
        shard_node = "shard-${shard}-node-${replica + 1}"
      }
    }
  ]...)
}

data "aws_availability_zones" "available" {
  state = "available"
}

data "aws_ami" "ubuntu" {
  most_recent = true
  owners      = ["099720109477"] # Canonical

  filter {
    name   = "name"
    values = ["ubuntu/images/hvm-ssd/ubuntu-jammy-22.04-amd64-server-*"]
  }
}

resource "aws_vpc" "nexusdb" {
  cidr_block           = "10.40.0.0/16"
  enable_dns_hostnames = true

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_subnet" "nexusdb" {
  vpc_id                  = aws_vpc.nexusdb.id
  cidr_block              = "10.40.1.0/24"
  availability_zone       = data.aws_availability_zones.available.names[0]
  map_public_ip_on_launch = true

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_internet_gateway" "nexusdb" {
  vpc_id = aws_vpc.nexusdb.id

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_route_table" "nexusdb" {
  vpc_id = aws_vpc.nexusdb.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.nexusdb.id
  }

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_route_table_association" "nexusdb" {
  subnet_id      = aws_subnet.nexusdb.id
  route_table_id = aws_route_table.nexusdb.id
}

resource "aws_security_group" "nexusdb" {
  name        = "nexusdb"
  description = "NexusDB nodes: intra-cluster gRPC, admin-only SSH and metrics"
  vpc_id      = aws_vpc.nexusdb.id

  ingress {
    description = "gRPC between cluster members"
    from_port   = 50051
    to_port     = 50051
    protocol    = "tcp"
    self        = true
  }

  ingress {
    description = "SSH (admin only)"
    from_port   = 22
    to_port     = 22
    protocol    = "tcp"
    cidr_blocks = [var.admin_cidr]
  }

  ingress {
    description = "Metrics (admin only)"
    from_port   = 39051
    to_port     = 39051
    protocol    = "tcp"
    cidr_blocks = [var.admin_cidr]
  }

  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_instance" "node" {
  for_each = local.nodes

  ami                    = data.aws_ami.ubuntu.id
  instance_type          = var.instance_type
  key_name               = var.key_name
  subnet_id              = aws_subnet.nexusdb.id
  vpc_security_group_ids = [aws_security_group.nexusdb.id]

  root_block_device {
    volume_size = var.volume_size_gb
    volume_type = "gp3"
  }

  user_data = base64encode(templatefile("${path.module}/user-data.sh.tmpl", {
    image     = var.image
    self_id   = each.value.id
    self_host = "${each.value.shard_node}.nexusdb.internal"
    grpc_port = 50051
    peers_csv = join(",", [
      for name, node in local.nodes : "${node.id}=${node.shard_node}.nexusdb.internal:50051" if node.shard == each.value.shard
    ])
  }))

  tags = merge(var.tags, { Name = "nexusdb-${each.value.shard_node}" })
}

resource "aws_route53_zone" "nexusdb" {
  name = "nexusdb.internal"

  vpc {
    vpc_id = aws_vpc.nexusdb.id
  }

  tags = merge(var.tags, { Name = "nexusdb" })
}

resource "aws_route53_record" "node" {
  for_each = local.nodes

  zone_id = aws_route53_zone.nexusdb.zone_id
  name    = "${each.key}.nexusdb.internal"
  type    = "A"
  ttl     = 60
  records = [aws_instance.node[each.key].private_ip]
}
