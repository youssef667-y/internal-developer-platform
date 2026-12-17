output "execution_role_arn" {
  value = aws_iam_role.ecs_execution.arn
}

output "control_plane_role_arn" {
  value = aws_iam_role.control_plane.arn
}
