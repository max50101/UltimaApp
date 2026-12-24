#!/usr/bin/env bash
# Run as the desktop user, from a local terminal outside Ultima.
set -euo pipefail
fail() { printf '%s\n' "$1" >&2; exit 1; }
(( EUID > 0 )) || fail "Run as your desktop user. The installer will request sudo."
unit="ultima-terminal@$UID.service"
credential="/etc/credstore.encrypted/ultima-terminal-$UID"
scripts=$(cd -- "$(dirname -- "$0")" && pwd)
app="$scripts/../../kmp/apps/desktop/build/compose/binaries/main/app/Ultima"
target="$HOME/.local/lib/ultima"

case "${1:-}" in
    --disable)
        sudo systemctl disable --now "$unit"
        sudo rm -f -- "$credential"
        exit 0 ;;
    --enable) ;;
    *) fail "Use --enable to enroll or --disable to stop and remove the encrypted grant." ;;
esac
[[ -x "$app/bin/Ultima" ]] || fail "Build :apps:desktop:createDistributable first."
[[ -z ${ULTIMA_DATA_DIR:-} && ${XDG_DATA_HOME:-$HOME/.local/share} == "$HOME/.local/share" ]] ||
    fail "Use the default desktop workspace selector for boot terminals."
[[ $(loginctl show-user "$UID" -p Linger --value) == yes ]] || fail "Set up VPN boot and user lingering first."
systemctl --user is-active --quiet graphical-session.target || fail "Enroll from a graphical session."
if pgrep -u "$UID" -x Ultima >/dev/null; then
    fail "Quit Ultima first. Its open terminals will close."
fi
systemd-analyze verify "$scripts/ultima-terminal@$UID.service"
if ! systemd-creds has-tpm2 --quiet; then
    fail "TPM2 support is incomplete. Check systemd-creds has-tpm2 and the Ubuntu TPM libraries."
fi

printf '%s\n' "Allow trusted devices with the Remote Start password to run shells as $USER before login." \
    "The host will seal Ultima device credentials and the verifier to this PC's TPM."
sudo -v
sudo test -d /etc/credstore.encrypted || sudo install -d -m 0700 /etc/credstore.encrypted
"$app/bin/Ultima" --enroll-boot-terminal
# Confirm PID 1 can load the sealed credential before enabling automatic startup.
sudo systemd-run --quiet --wait --collect --property="User=$UID" \
    --property="LoadCredentialEncrypted=ultima-terminal-$UID:$credential" /usr/bin/true
mkdir -p "$target"
ln -sfnT "$(realpath "$app")" "$target/boot-host"
if codex=$(type -P codex); then
    ln -sfnT "$(dirname "$codex")" "$target/boot-tools"
fi
sudo install -m 0644 "$scripts/ultima-terminal@.service" /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable "$unit"
printf '%s\n' "Enabled for next boot. Local graphical login closes all pre-login terminals."
