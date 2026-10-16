#!/system/bin/sh
# 把格式化好的临时文件**不覆盖地**发布为最终文件名。
#
# 为什么不能只看 mv 的退出码：阶段 0 实测 `mv -n` 在跳过同名目标时**仍然返回 0**，
# 于是「跳过」会被当成成功，用户得到一个指向不存在文件的记录。这里改为核验结果：
# 目标确实存在、源确实消失、大小一致，三者都成立才报成功。
#
# 参数：
#   $1 SRC  临时文件绝对路径
#   $2 DST  最终文件绝对路径

SRC=$1
DST=$2

if [ -z "$SRC" ] || [ -z "$DST" ]; then
    echo "Error: Missing publish path"
    exit 1
fi

# 绝不覆盖：目标已存在就让调用方改名，而不是替用户做决定。
if [ -e "$DST" ]; then
    echo "Error: Target already exists"
    exit 1
fi

if [ ! -f "$SRC" ]; then
    echo "Error: Temporary file is missing"
    exit 1
fi

# 必须同目录：跨文件系统的重命名不是原子操作，发布可能在中途失败。
SRC_DIR=$(dirname "$SRC")
DST_DIR=$(dirname "$DST")
if [ "$SRC_DIR" != "$DST_DIR" ]; then
    echo "Error: Publish must stay in the same directory"
    exit 1
fi

SRC_SIZE=$(wc -c < "$SRC" 2>/dev/null | tr -d '[:space:]')
if [ -z "$SRC_SIZE" ]; then
    echo "Error: Could not read temporary file size"
    exit 1
fi

# 同目录重命名；-n 保证不覆盖。退出码不可信，下面逐项核验。
mv -n "$SRC" "$DST" 2>/dev/null

if [ ! -f "$DST" ]; then
    echo "Error: Publish did not complete"
    exit 1
fi
if [ -e "$SRC" ]; then
    echo "Error: Source still present after publish"
    exit 1
fi
DST_SIZE=$(wc -c < "$DST" 2>/dev/null | tr -d '[:space:]')
if [ "$SRC_SIZE" != "$DST_SIZE" ]; then
    echo "Error: Published size mismatch"
    exit 1
fi

echo "Success"
exit 0
