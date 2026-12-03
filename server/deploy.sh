#!/usr/bin/env bash
# 部署点评服务到阿里云 ECS。在本机执行，不进服务器手敲。
#
#   bash server/deploy.sh            # 首次部署 / 更新
#
# 遵守记忆里的规则：另开端口（8787）、不碰 nginx、非 root、内存硬上限。
set -euo pipefail

cd "$(dirname "$0")"
HOST="${HOST:-ali-ecs}"
PORT="${PORT:-8787}"
REMOTE_DIR=/opt/njfu-review

echo "==> 打包服务端文件"
tar czf /tmp/njfu-review.tgz review_server.py

echo "==> 上传到 $HOST:$REMOTE_DIR"
ssh "$HOST" "mkdir -p $REMOTE_DIR /var/lib/njfu-review"
scp -q /tmp/njfu-review.tgz "$HOST:/tmp/"
ssh "$HOST" "tar xzf /tmp/njfu-review.tgz -C $REMOTE_DIR && rm /tmp/njfu-review.tgz"

echo "==> 创建专用用户（已存在则跳过）"
ssh "$HOST" "id -u njfu-review >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin njfu-review"
ssh "$HOST" "chown -R njfu-review:njfu-review $REMOTE_DIR /var/lib/njfu-review"

echo "==> 安装 systemd 单元"
scp -q njfu-review.service "$HOST:/etc/systemd/system/njfu-review.service"
ssh "$HOST" "systemctl daemon-reload && systemctl enable --now njfu-review && systemctl restart njfu-review"

echo "==> 等待启动 + 健康检查"
sleep 2
ssh "$HOST" "curl -sf http://127.0.0.1:$PORT/api/health && echo || (journalctl -u njfu-review -n 30 --no-pager; exit 1)"

echo "==> 检查端口是否对外可达"
PUBLIC_IP="$(ssh "$HOST" "curl -sf --max-time 5 ifconfig.me || echo 121.196.246.16")"
echo "    公网地址：http://$PUBLIC_IP:$PORT"
echo "    注意：阿里云安全组需放行 TCP $PORT，否则手机连不上"
echo
echo "完成。客户端 ReviewApi.BASE_URL 填：http://$PUBLIC_IP:$PORT"
