# 保留堆栈的文件和行号，和同一次构建的 mapping.txt 一起用 retrace 还原。
-keepattributes SourceFile,LineNumberTable
# Manifest 入口由 AAPT 生成规则。反射只调用系统类，无需保留应用包。
