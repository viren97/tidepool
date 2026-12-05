# Tidepool's own state: RDS Postgres, reachable only from the cluster (MVP.md §2, §6.2; backlog H5).

resource "aws_db_subnet_group" "tidepool" {
  name       = "${var.cluster_name}-tidepool"
  subnet_ids = module.vpc.private_subnets
}

resource "aws_security_group" "rds" {
  name        = "${var.cluster_name}-tidepool-rds"
  description = "Postgres for tidepool-server, from the EKS cluster only"
  vpc_id      = module.vpc.vpc_id
}

# Managed node groups without a launch template use the cluster security group, so this admits the pods.
resource "aws_vpc_security_group_ingress_rule" "rds_from_cluster" {
  security_group_id            = aws_security_group.rds.id
  referenced_security_group_id = aws_eks_cluster.this.vpc_config[0].cluster_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = 5432
  to_port                      = 5432
}

resource "random_password" "rds" {
  length  = 32
  special = false
}

resource "aws_db_instance" "tidepool" {
  identifier                 = "${var.cluster_name}-tidepool"
  engine                     = "postgres"
  engine_version             = var.rds_engine_version
  instance_class             = var.rds_instance_class
  allocated_storage          = 20
  storage_type               = "gp3"
  storage_encrypted          = true
  db_name                    = "tidepool"
  username                   = "tidepool"
  password                   = random_password.rds.result
  db_subnet_group_name       = aws_db_subnet_group.tidepool.name
  vpc_security_group_ids     = [aws_security_group.rds.id]
  backup_retention_period    = 7
  auto_minor_version_upgrade = true
  deletion_protection        = true
  final_snapshot_identifier  = "${var.cluster_name}-tidepool-final"
}
