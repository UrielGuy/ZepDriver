#!/bin/sh
# prints what the server offered; configures the address on bound
[ "$1" = bound ] || [ "$1" = renew ] || exit 0
echo "ip=$ip mask=$subnet router=$router dns=$dns domain=$domain search=$search lease=$lease"
ip addr flush dev $interface; ip addr add $ip/$mask dev $interface
