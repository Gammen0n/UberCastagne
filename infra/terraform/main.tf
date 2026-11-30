terraform {
  required_version = ">= 1.10, < 2.0"

  backend "local" {}
}

variable "release_dir" {
  type = string
}

variable "env_file" {
  type = string
}

variable "image_env_file" {
  type = string
}

resource "terraform_data" "release" {
  triggers_replace = [var.release_dir, filesha256(var.image_env_file)]

  provisioner "local-exec" {
    working_dir = var.release_dir
    environment = {
      APP_ENV_FILE   = var.env_file
      IMAGE_ENV_FILE = var.image_env_file
    }
    command = "bash infra/rollout.sh"
  }
}
