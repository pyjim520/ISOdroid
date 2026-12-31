#!/system/bin/sh
# 只读/无害探测当前 root 环境的 resetprop 是否支持 -n（跳过 property_service 直接写属性）。
# 只操作自定义调试属性 debug.isodroid.silent_probe，绝不触碰任何 USB 属性。

if hal_silent_prop_supported; then
    echo "Success"
else
    echo "Error: Silent property write is not supported on this device"
    exit 1
fi
