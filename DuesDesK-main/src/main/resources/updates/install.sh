#!/bin/sh
# Installs a downloaded DuesDesk update once the app has closed. Started by UpdateService.
# The new app is copied next to the old one first, so the old one stays in place until the new one is complete.
pid=$1; image=$2; app=$3; reopen=$4
i=0
while kill -0 "$pid" 2>/dev/null; do
  i=$((i + 1)); [ "$i" -gt 60 ] && exit 1
  sleep 1
done
mount=$(mktemp -d) || exit 1
new="$app.new"; old="$app.old"
rm -rf "$new"
if hdiutil attach -nobrowse -readonly -mountpoint "$mount" "$image" && ditto "$mount/DuesDesk.app" "$new"; then
  rm -rf "$old"
  if mv "$app" "$old"; then
    if mv "$new" "$app"; then rm -rf "$old"; else mv "$old" "$app"; fi
  fi
fi
rm -rf "$new"
hdiutil detach "$mount" -force
[ "$reopen" = yes ] && open "$app"
exit 0
