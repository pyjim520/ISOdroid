#!/system/bin/sh
# 页面刷新只检查命令选项，不设置任何属性。

if hal_silent_prop_supported; then
    echo "Success"
else
    echo "Error: Silent property write is not supported on this device"
    exit 1
fi
