#!/bin/sh
# Builds the sandbox the opt-in integration tests run against: a "pi" network
# namespace running a real NetworkManager (from the root filesystem given, so
# several NM versions can be tried through debootstrap chroots) joined by two
# veth pairs to a "cl" namespace that plays the phones joining the Pi.
#
#   pinet-it-env.sh up [ROOT]    ROOT defaults to /
#   pinet-it-env.sh down
#
# With PINET_IT_SSH_USER and PINET_IT_SSH_PASSWORD set, `up` also makes that
# (non-root) user inside ROOT, lets it sudo with its password, asked for every
# time, and runs ROOT's sshd on the Pi side of one more veth pair, ssh0, whose
# other end stays in this namespace: the tests can then log in to
# 172.31.98.2 port 22 the way the app does. ROOT needs openssh-server and sudo.
#
# Needs root, and wipes ROOT's saved NetworkManager profiles: only run it in a
# throwaway container. There is no systemd in such a sandbox, so `up` also installs
# systemctl-shim.sh as /usr/local/sbin/systemctl inside ROOT.
set -u
here=$(cd "$(dirname "$0")" && pwd)
state=/run/pinet-it

down() {
    old=$(cat $state/root 2>/dev/null || echo /)
    for f in $state/*.pid; do [ -e "$f" ] && kill "$(cat "$f")" 2>/dev/null; done
    sleep 1
    pkill -f 'dnsmasq.*NetworkManager/dnsmasq-shared.d' 2>/dev/null
    pkill -f portal-redirect.py 2>/dev/null
    ip netns del pi 2>/dev/null
    ip netns del cl 2>/dev/null
    ip link del pinet-it-ssh 2>/dev/null
    if [ -s $state/ssh-user ]; then
        user=$(cat $state/ssh-user)
        in_old="chroot $old"
        [ "$old" = / ] && in_old=
        $in_old pkill -u "$user" 2>/dev/null
        $in_old userdel -r "$user" 2>/dev/null
        rm -f "$old/etc/sudoers.d/pinet-it"
    fi
    if [ "$old" != / ]; then
        for m in dev proc run; do umount -R -l "$old/$m" 2>/dev/null; done
    fi
    rm -rf $state
}

up() {
    root=${1:-/}
    down
    mkdir -p $state && echo "$root" > $state/root
    ip netns add pi && ip netns add cl
    ip link add veth0 netns pi type veth peer name c0 netns cl
    ip link add veth1 netns pi type veth peer name c1 netns cl
    # "upstream" link the tests SSH in over, so there is a management device.
    ip link add mgmt0 netns pi type veth peer name m0 netns cl
    for i in lo c0 c1 m0; do ip -n cl link set $i up; done
    ip -n cl addr add 172.31.99.1/24 dev m0
    ip -n pi link set lo up

    in_root="chroot $root"
    [ "$root" = / ] && in_root=
    if [ "$root" != / ]; then
        mount -t proc proc "$root/proc"
        mount --rbind /dev "$root/dev" && mount --make-rslave "$root/dev"
        mount -t tmpfs tmpfs "$root/run"
        # dnsmasq will not start without a resolv.conf; a chroot's is often a dangling link into /run.
        [ -e "$root/etc/resolv.conf" ] || { rm -f "$root/etc/resolv.conf"; : > "$root/etc/resolv.conf"; }
    fi
    mkdir -p "$root/run/dbus" "$root/etc/NetworkManager/conf.d" "$root/usr/local/sbin"
    rm -f "$root/run/dbus/pid" "$root/run/dbus/system_bus_socket"
    cat > "$root/etc/NetworkManager/conf.d/00-pinet-it.conf" <<CONF
[main]
dns=none
rc-manager=unmanaged
no-auto-default=*
plugins=keyfile
${PINET_IT_FIREWALL:+firewall-backend=$PINET_IT_FIREWALL}
[keyfile]
unmanaged-devices=interface-name:eth0;interface-name:ifb*
[device]
managed=1
CONF
    # Ubuntu ships these; Raspberry Pi OS does not.
    for f in 10-globally-managed-devices.conf 10-dns-resolved.conf 10-default-firewall-use-iptables.conf; do
        : > "$root/etc/NetworkManager/conf.d/$f"
    done
    # Start from no saved profiles (Ubuntu's NetworkManager keeps them in netplan).
    rm -f "$root"/etc/NetworkManager/system-connections/* "$root"/etc/netplan/90-NM-* \
        "$root"/etc/NetworkManager/dnsmasq-shared.d/pinet-* "$root"/var/lib/NetworkManager/*.leases
    install -m 755 "$here/systemctl-shim.sh" "$root/usr/local/sbin/systemctl"

    $in_root dbus-uuidgen --ensure 2>/dev/null
    $in_root dbus-daemon --system --fork --print-pid > $state/dbus.pid
    # A read-only /sys tells NetworkManager it is in a container and must not
    # wait for udev, which is not running here.
    setsid ip netns exec pi unshare -m sh -c "
        mount -t sysfs -o ro sysfs $root/sys 2>/dev/null || mount -o remount,ro,bind /sys
        exec $in_root NetworkManager --debug --log-level=INFO" > $state/nm.log 2>&1 &
    echo $! > $state/nm.pid
    for i in 1 2 3 4 5 6 7 8 9 10; do
        ip netns exec pi $in_root nmcli -t -f RUNNING general 2>/dev/null | grep -q '^running' && break
        sleep 1
    done
    ip netns exec pi $in_root nmcli connection add type ethernet ifname mgmt0 con-name uplink \
        ipv4.method manual ipv4.addresses 172.31.99.2/24 ipv6.method disabled >/dev/null
    if [ -n "${PINET_IT_SSH_USER:-}" ]; then
        ip link add pinet-it-ssh type veth peer name ssh0 netns pi
        ip addr add 172.31.98.1/24 dev pinet-it-ssh
        ip link set pinet-it-ssh up
        ip netns exec pi $in_root nmcli connection add type ethernet ifname ssh0 con-name sshlink \
            ipv4.method manual ipv4.addresses 172.31.98.2/24 ipv6.method disabled >/dev/null
        echo "$PINET_IT_SSH_USER" > $state/ssh-user
        $in_root useradd -m -s /bin/sh "$PINET_IT_SSH_USER"
        echo "$PINET_IT_SSH_USER:$PINET_IT_SSH_PASSWORD" | $in_root chpasswd
        # No cached credentials: every sudo has to ask, as the first one after login does.
        printf '%s ALL=(ALL:ALL) ALL\nDefaults:%s timestamp_timeout=0\n' "$PINET_IT_SSH_USER" "$PINET_IT_SSH_USER" \
            > "$root/etc/sudoers.d/pinet-it"
        chmod 440 "$root/etc/sudoers.d/pinet-it"
        mkdir -p "$root/run/sshd"
        $in_root ssh-keygen -A >/dev/null
        setsid ip netns exec pi $in_root /usr/sbin/sshd -D -e -p 22 -o UsePAM=no -o PasswordAuthentication=yes \
            > $state/sshd.log 2>&1 &
        echo $! > $state/sshd.pid
    fi
    ip netns exec pi $in_root nmcli -t -f RUNNING,VERSION general
}

case "${1:-}" in
    up) shift; up "$@" ;;
    down) down ;;
    *) echo "usage: $0 up [ROOT] | down" >&2; exit 2 ;;
esac
