#!/bin/sh
# Starts Samba, OpenSSH and a WebDAV server on this machine for
# NetworkFoldersTest, all serving one new folder to a throwaway account. For
# ReachTest it also stands in for a router, at an address only this machine has.
# Needs root, and the packages samba, openssh-server, iproute2 and wsgidav (from pip).
# Only for a machine that's thrown away afterwards, like a CI runner.
set -eu
dir=${1:?Usage: test-folder-servers.sh <empty folder>}
wsgidav=${WSGIDAV:-wsgidav}
id swarmtest >/dev/null 2>&1 || useradd -m swarmtest
echo 'swarmtest:folder-pass' | chpasswd
mkdir -p "$dir/share" "$dir/outside" "$dir/samba" /run/sshd
echo hidden > "$dir/outside/secret.txt"
chown -R swarmtest "$dir/share" "$dir/outside"
chmod 755 "$dir"
cat > "$dir/smb.conf" <<EOF
[global]
smb ports = 4450
bind interfaces only = yes
interfaces = lo
map to guest = Bad User
private dir = $dir/samba
lock directory = $dir/samba
state directory = $dir/samba
cache directory = $dir/samba
pid directory = $dir/samba
ncalrpc dir = $dir/samba
log file = $dir/samba/log
disable spoolss = yes
load printers = no
[files]
path = $dir/share
writable = yes
guest ok = no
[open]
path = $dir/share
guest ok = yes
read only = yes
EOF
printf 'folder-pass\nfolder-pass\n' | smbpasswd -c "$dir/smb.conf" -a -s swarmtest
smbd -D -s "$dir/smb.conf"
ip addr show dev lo | grep -q 10.77.0.1 || ip addr add 10.77.0.1/32 dev lo
ssh-keygen -q -t ed25519 -N '' -f "$dir/host_key"
ssh-keygen -q -t ed25519 -N 'key-pass' -f "$dir/user_key"
cp "$dir/user_key.pub" "$dir/authorized_keys"
chmod 644 "$dir/authorized_keys" "$dir/user_key"
cat > "$dir/sshd_config" <<EOF
Port 2220
ListenAddress 127.0.0.1
ListenAddress 10.77.0.1
HostKey $dir/host_key
AuthorizedKeysFile $dir/authorized_keys
StrictModes no
PasswordAuthentication yes
UsePAM no
PidFile $dir/sshd.pid
Subsystem sftp internal-sftp
LogLevel DEBUG1
EOF
# The test reads what was agreed on, and sshd only lets root see a log it made.
install -m 644 /dev/null "$dir/sshd.log"
"$(command -v sshd || echo /usr/sbin/sshd)" -f "$dir/sshd_config" -E "$dir/sshd.log"
# One that's as old as some routers, and doesn't know anything newer.
ssh-keygen -q -t rsa -b 2048 -N '' -f "$dir/old_key"
cat > "$dir/old_config" <<EOF
Port 2221
ListenAddress 10.77.0.1
HostKey $dir/old_key
PasswordAuthentication yes
UsePAM no
PidFile $dir/old.pid
KexAlgorithms diffie-hellman-group14-sha1
HostKeyAlgorithms ssh-rsa
Ciphers aes128-cbc
MACs hmac-sha1
EOF
"$(command -v sshd || echo /usr/sbin/sshd)" -f "$dir/old_config" -E "$dir/old.log"
cat > "$dir/dav.yaml" <<EOF
host: 127.0.0.1
port: 8089
provider_mapping:
  "/dav files": "$dir/share"
simple_dc:
  user_mapping:
    "*":
      swarmtest: {password: folder-pass}
http_authenticator: {accept_basic: true, accept_digest: false, default_to_digest: false}
EOF
nohup "$wsgidav" -c "$dir/dav.yaml" > "$dir/dav.log" 2>&1 &
for _ in $(seq 50); do curl -s -o /dev/null http://127.0.0.1:8089/ && break; sleep 0.2; done
chmod -R a+rwX "$dir/share"
