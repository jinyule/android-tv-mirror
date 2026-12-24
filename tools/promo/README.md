# 宣传图

运行 `tools/promo/build.sh` 可以重出界面图、风景图和链接分享卡片。两端的 `PromoShotsTest` 用真界面代码画界面，`scene.mjs` 画界面里的风景，`scan-bg.html` 拼扫码取景。两张真电视截图是 `tv-blocked.webp` 和 `tv-manage.webp`。

首页照片是 `docs/img/hero.webp`。换照片时，把同一个场景也存一份到这里的 `og-photo.webp`，再运行 `tools/promo/build.sh --og-only`。分享卡片的文字、排版和照片裁切在 `og.html` 里改。
界面改了就重跑一次，再一张张打开看；电视名、地址、App 都只用示例，二维码内容是宣传页网址，可以用 `swift tools/testsender/qr-decode.swift <图片>` 验（先用 `dwebp` 转成 PNG）。
