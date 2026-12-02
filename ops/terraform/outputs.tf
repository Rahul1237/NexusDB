output "nodes" {
  description = "Per-node public and private addresses"
  value = {
    for name, node_config in local.nodes : name => {
      hostname    = "${node_config.shard_node}.nexusdb.internal"
      public_ip   = aws_instance.node[name].public_ip
      private_ip  = aws_instance.node[name].private_ip
      grpc        = "${aws_instance.node[name].public_ip}:50051"
      metrics_url = "http://${aws_instance.node[name].public_ip}:39051/metrics"
    }
  }
}
