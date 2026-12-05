# Secrets Manager entries the Helm chart reads (MVP.md §6.2–6.5). tidepool/rds is filled here; github and
# slack are created empty and filled by hand (§6.3, §6.4), so their values never pass through Terraform.

resource "aws_secretsmanager_secret" "rds" {
  name        = "tidepool/rds"
  description = "Tidepool's RDS connection"
}

resource "aws_secretsmanager_secret_version" "rds" {
  secret_id = aws_secretsmanager_secret.rds.id

  secret_string = jsonencode({
    host     = aws_db_instance.tidepool.address
    port     = aws_db_instance.tidepool.port
    dbname   = aws_db_instance.tidepool.db_name
    username = aws_db_instance.tidepool.username
    password = random_password.rds.result
  })
}

resource "aws_secretsmanager_secret" "integrations" {
  for_each = {
    github = "GitHub App credentials: appId, installationId, webhookSecret, privateKey (MVP.md §6.3)"
    slack  = "Slack tokens: appToken, botToken, clientId, clientSecret (MVP.md §6.4)"
  }

  name        = "tidepool/${each.key}"
  description = each.value
}
