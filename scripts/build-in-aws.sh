#!/usr/bin/env bash
# Builds a container image inside AWS (CodeBuild) and pushes it to ECR, for machines whose uplink
# is too slow to push images (infra/README.md, "Building images in AWS"). Needs
# image_builder_enabled = true in the environment.
#
#   scripts/build-in-aws.sh <context dir> <repository url> <tag>
#   scripts/build-in-aws.sh warmup "$(terraform -chdir=infra/environments/dev output -raw control_plane_ecr_repository_url)" "$(git rev-parse --short HEAD)"
#
# The context is zipped from the working tree, without build output or dependencies, so
# uncommitted changes are built too. Uses AWS_PROFILE / AWS_REGION like the AWS CLI.
set -euo pipefail

if [ $# -ne 3 ]; then
  echo "usage: $0 <context dir> <repository url> <tag>" >&2
  exit 2
fi
CONTEXT=$1 REPOSITORY=$2 TAG=$3
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TF="$ROOT/infra/environments/dev"
PROJECT=$(terraform -chdir="$TF" output -raw image_builder_project)
BUCKET=$(terraform -chdir="$TF" output -raw image_builder_bucket)
if [ -z "$PROJECT" ] || [ "$PROJECT" = "null" ]; then
  echo "No image builder: set image_builder_enabled = true and apply" >&2
  exit 1
fi

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
KEY="contexts/$(basename "$CONTEXT")-$TAG-$(date +%s).zip"

# Python's zipfile, so this works the same in Git Bash on Windows and on Linux.
python - "$CONTEXT" "$WORK/context.zip" <<'PY'
import os, sys, zipfile
src, out = sys.argv[1], sys.argv[2]
skip = {"build", "node_modules", "dist", ".gradle", ".git", "bin", "out"}
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for root, dirs, files in os.walk(src):
        dirs[:] = [d for d in dirs if d not in skip]
        for name in files:
            if name.startswith(".env") or name.endswith(".tsbuildinfo"):
                continue
            path = os.path.join(root, name)
            info = zipfile.ZipInfo.from_file(path, os.path.relpath(path, src).replace(os.sep, "/"))
            info.create_system = 3  # Unix, so that the modes below are honoured when unzipped
            mode = 0o755 if name == "gradlew" or name.endswith(".sh") else 0o644
            info.external_attr = (0o100000 | mode) << 16
            with open(path, "rb") as f:
                z.writestr(info, f.read(), zipfile.ZIP_DEFLATED)
print(f"context: {os.path.getsize(out) // 1024} KB")
PY

aws s3 cp --only-show-errors "$WORK/context.zip" "s3://$BUCKET/$KEY"
BUILD=$(aws codebuild start-build --project-name "$PROJECT" \
  --source-location-override "$BUCKET/$KEY" \
  --environment-variables-override "name=IMAGE_REPOSITORY,value=$REPOSITORY,type=PLAINTEXT" "name=IMAGE_TAG,value=$TAG,type=PLAINTEXT" \
  --query build.id --output text)
echo "build: $BUILD"

while true; do
  sleep 15
  read -r STATUS PHASE < <(aws codebuild batch-get-builds --ids "$BUILD" \
    --query 'builds[0].[buildStatus,currentPhase]' --output text)
  [ "$STATUS" != "IN_PROGRESS" ] && break
  echo "  $(date +%H:%M:%S) $PHASE"
done

if [ "$STATUS" != "SUCCEEDED" ]; then
  echo "build $STATUS; last log lines:" >&2
  GROUP=$(aws codebuild batch-get-builds --ids "$BUILD" --query 'builds[0].logs.groupName' --output text)
  STREAM=$(aws codebuild batch-get-builds --ids "$BUILD" --query 'builds[0].logs.streamName' --output text)
  MSYS_NO_PATHCONV=1 aws logs get-log-events --log-group-name "$GROUP" --log-stream-name "$STREAM" \
    --limit 40 --query 'events[].message' --output text >&2 || true
  exit 1
fi
echo "pushed ${REPOSITORY##*/}:$TAG"
