# 宣传图

`docs/img/` 里的图，除了 `tv-blocked`、`tv-manage` 两张是真电视截图，都由 `tools/promo/build.sh` 重出（约半分钟）：界面图是两端的 `PromoShotsTest` 用真界面代码画的，风景、主图、分享卡片由 `scene.mjs`、`hero.html` 画，扫码那张的取景由 `scan-bg.html` 拼。
界面改了就重跑一次，再一张张打开看；电视名、地址、App 都只用示例，二维码内容是宣传页网址，可以用 `swift tools/testsender/qr-decode.swift <图片>` 验（先用 `dwebp` 转成 PNG）。
