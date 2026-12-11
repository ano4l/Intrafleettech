#!/bin/sh
# Prepares a fresh Ubuntu 24.04 server for the production stack (progress.md P6-1). Run once, as root:
#
#   sh setup-server.sh <address or network allowed to use SSH>      e.g. 203.0.113.7  or  203.0.113.0/24
#
# It installs Docker from Ubuntu's own packages, adds swap, switches on automatic security updates, and sets the
# firewall: 80 and 443 (web), 5027 (trackers), SSH only from the address given. Nothing else is reachable.
# NOT YET RUN ON A REAL SERVER (written 2026-12-11): read it before you run it.
set -eu
[ "$(id -u)" = 0 ] || { echo "run this as root" >&2; exit 1; }
[ $# -eq 1 ] || { echo "usage: $0 <address or network allowed to use SSH>" >&2; exit 2; }
SSH_FROM=$1

export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y docker.io docker-compose-v2 ufw unattended-upgrades

# 2 GB of swap: the services' memory limits add up to most of a 4 GB server.
if ! swapon --show | grep -q /swapfile; then
    fallocate -l 2G /swapfile
    chmod 600 /swapfile
    mkswap /swapfile
    swapon /swapfile
    echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
sysctl -w vm.swappiness=10
echo 'vm.swappiness=10' > /etc/sysctl.d/60-intrafleettech.conf

# Security updates install themselves; the server does not reboot by itself.
dpkg-reconfigure -f noninteractive unattended-upgrades

# Firewall. Docker publishes container ports past ufw, so the rules below describe the intent and protect
# everything that is NOT a container; what containers publish is decided in docker-compose.prod.yml (80, 443,
# 5027, and Traccar's screen on the loopback address only). Use the hosting provider's own firewall as well, with
# the same three ports and SSH.
ufw default deny incoming
ufw default allow outgoing
ufw allow from "$SSH_FROM" to any port 22 proto tcp
ufw allow 80/tcp
ufw allow 443/tcp
ufw allow 5027/tcp
ufw --force enable

# SSH: keys only.
sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication no/' /etc/ssh/sshd_config
systemctl reload ssh

mkdir -p /opt/intrafleettech
chmod 750 /opt/intrafleettech
systemctl enable --now docker

echo
echo "Done. Next (docs/runbook.md, 'First installation'):"
echo "  1. copy the repository's deploy/ folder to /opt/intrafleettech/deploy"
echo "  2. sh /opt/intrafleettech/deploy/prod/new-prod-env.sh <email> <web name> <tracker name>, then fill it in"
echo "  3. sh /opt/intrafleettech/deploy/prod/deploy.sh <version>"
