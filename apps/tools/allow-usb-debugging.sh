#!/system/bin/sh
# Approves the next "Allow USB debugging?" prompt with "Always allow" ticked. Logs to /data/local/tmp/allow.log.
L=/data/local/tmp/allow.log
echo start > $L
i=0
while [ $i -lt 60 ]; do
  if dumpsys window | grep -q "mCurrentFocus.*UsbDebuggingActivity"; then
    echo "found after $i s" >> $L
    sleep 3
    uiautomator dump /data/local/tmp/a1.xml >/dev/null 2>&1
    echo "before: $(grep -o 'alwaysUse[^>]*' /data/local/tmp/a1.xml | grep -o 'checked="[a-z]*"')" >> $L
    input tap 538 979
    sleep 2
    uiautomator dump /data/local/tmp/a2.xml >/dev/null 2>&1
    echo "after tap: $(grep -o 'alwaysUse[^>]*' /data/local/tmp/a2.xml | grep -o 'checked="[a-z]*"')" >> $L
    input tap 838 1073
    echo "tapped OK" >> $L
    exit 0
  fi
  i=$((i+1)); sleep 1
done
echo timeout >> $L
