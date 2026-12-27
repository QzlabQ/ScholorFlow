#!/bin/sh
# 在已通过检查的提交上运行。只把静态产物、配置和各自的 JAR 送给 Docker。
set -eu
caller_dir=$(pwd)
cd "$(dirname "$0")/.."
ROOT=$(pwd)
revision=$(git rev-parse HEAD)
# 前端编译响应校验代码、后端打包检索映射时都要读取设计文件。
set -- frontend backend deploy docs/构件设计/接口设计/openapi.yaml docs/构件设计/数据库设计/css
if ! git diff --quiet "$revision" -- "$@" scripts/build-images.sh; then
    echo "Commit build inputs first." >&2
    exit 1
fi
[ "$(node -v)" = v24.24.0 ] && [ "$(npm -v)" = 11.21.3 ] || {
    echo "Use Node 24.24.0 and npm 11.21.3." >&2
    exit 1
}
raw_artifact_dir=${SF_BUILD_ARTIFACT_DIR:-"$ROOT/.local/build/$revision"}
case "$raw_artifact_dir" in
    /*) artifact_dir=$raw_artifact_dir ;;
    *) artifact_dir="$caller_dir/$raw_artifact_dir" ;;
esac
mkdir -p "$artifact_dir"
artifact_dir=$(cd "$artifact_dir" && pwd)
work=$(mktemp -d)
trap 'rm -r "$work"' EXIT
git archive "$revision" -- "$@" | tar -x -C "$work"
cd "$work"
(cd frontend && npm ci --no-audit --no-fund && npm run build)
# 在宿主机用 Wrapper 校验并解压 Maven ZIP。构建容器只挂载依赖缓存和 Wrapper 发行包。
(cd backend && ./mvnw -v)
cache=${MAVEN_USER_HOME:-$HOME/.m2}
mkdir -p "$cache/repository"
docker run --rm --platform linux/amd64 -u "$(id -u):$(id -g)" \
    -e HOME=/tmp -e MAVEN_USER_HOME=/tmp/.m2 -e MAVEN_OPTS=-Duser.home=/tmp \
    -v "$cache/wrapper/dists:/tmp/.m2/wrapper/dists:ro" \
    -v "$cache/repository:/tmp/.m2/repository" \
    -v "$work:/src" -w /src/backend eclipse-temurin:21.0.13.1_2-jdk-jammy \
    ./mvnw -B -ntp -DskipTests package

build() {
    docker build --platform linux/amd64 --label "org.opencontainers.image.revision=$revision" \
        --label "org.opencontainers.image.source=https://github.com/QzlabQ/ScholorFlow" \
        -t "scholarflow/$1:$revision" -f "$2" "$3"
}

mkdir site
cp deploy/web/nginx.conf site/
mv frontend/dist site/
build frontend deploy/web/Dockerfile site
for role in web worker; do
    mkdir "$role"
    cp backend/scholar-"$role"/target/scholar-"$role"-*.jar "$role/app.jar"
    build "$role" deploy/Dockerfile "$role"
done
docker pull flyway/flyway:12.11.0-alpine
docker tag flyway/flyway:12.11.0-alpine "scholarflow/migration:$revision"
docker pull postgres:16.16-alpine
docker tag postgres:16.16-alpine "scholarflow/postgres:$revision"
docker save -o "$artifact_dir/images.tar" \
    "scholarflow/frontend:$revision" "scholarflow/web:$revision" \
    "scholarflow/worker:$revision" "scholarflow/migration:$revision" \
    "scholarflow/postgres:$revision"
printf 'Release image archive: %s\n' "$artifact_dir/images.tar"
printf 'SF_IMAGE_TAG=%s\n' "$revision"
