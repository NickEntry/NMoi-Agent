# 构建与这台机器上的 target/ 占用

> 这份文件只讲一件在别的机器上不存在、在这台机器上会一直发生的事：
> `target/` 会自己长到十几 GB，而且是**编译产物的一种形态**，不是普通的缓存膨胀。
>
> 结论放在最前面：**别手删 `target/**/.l2s.*`，要么不动，要么 `bash scripts/target_usage.sh --clean`。**

## 1. 现象（实测数字）

- 2026-10-31：`target/` **11 GB**，`target/debug` 8.1 GB，文件 10,828 个，
  其中 `.l2s.*` **14,346 个**（含符号链接与它们的实体）。
- `cargo clean` 之后从零编一遍（三套测试：core 580 / ffi 36+3 / storage 108，共 727 条）：
  **2 分 32 秒**，`target/` **3.2 GB**，一次全量构建自己就留下 **3,512 个 `.l2s.*`**。
- 清掉之后整个工作区 14 GB → **6.2 GB**。

## 2. 为什么会这样

这台机器的文件层在写入时会把内容落成两个名字：

```
deps/.l2s.nmoi_core-1598e98a891198c7.rlib0001.0001   ← 真正的字节
deps/.l2s.nmoi_core-1598e98a891198c7.rlib0001        ← 指向上面那个
```

rustc 每次编译都把 codegen 单元的对象文件、以及链接产物写到这类临时名上，
编完就不再引用它们；而**这一层不做删除**，于是每编一次攒一批。
`target/debug/incremental/` 里还会出现套娃式名字
（`.l2s..l2s..l2s.query-cache.bin0001.00020001`），连带 rustc 自己的 GC 也删不掉它们，
日志里就出现那串 `failed to garbage collect finalized incremental compilation session directory`。

一个 hello world 也能复现：`cargo new` + `cargo build` → 14 个 `.l2s.*`。
所以这不是本项目的配置问题，`/tmp` 里编也一样（同样是 14 个），换个 `CARGO_TARGET_DIR` 治不了。

## 3. 为什么不能删 `.l2s.*`

**顶层产物有时本身就是指向 `.l2s.*` 的符号链接。** 在 `cargo build` 之后见过：

```
target/debug/libnmoi_core.rlib -> deps/.l2s.libnmoi_core-1598e98a891198c7.rlib0001
target/debug/libnmoi_ffi.so    -> deps/.l2s.libnmoi_ffi.so0001
```

按名字删 `.l2s.*` 就把这些链接的目标抽走了：文件变成悬空链接，`du` 会报
`Operation not permitted`（看着像权限问题，其实是断链）。cargo 会在下一次构建时重建，
**不会坏数据**，但缓存等于白做——和 `cargo clean` 同一个代价，却多了一类"看着在、其实不在"的文件。

（2026-10-31 那次就是这么踩的：先删了 5 GB 的 `.l2s.*`，然后发现顶层产物全是悬空的，
最后照样 `cargo clean`。教训写在这里，别再走一遍。）

## 4. 做法

```bash
bash scripts/target_usage.sh             # 看：target 多大、.l2s 几个、incremental 多大
bash scripts/target_usage.sh --clean     # 超过 5 GB 就 cargo clean（默认阈值）
bash scripts/target_usage.sh --force     # 不管多大都清
```

- 阈值可用 `NMOI_TARGET_LIMIT_MB` 改。
- 有 `cargo` / `rustc` 在跑时脚本**拒绝执行**（边编边删等于把正在写的产物抽走）。
- 清理的代价是"下次构建从头编"，本机约 **2 分半**；不清理的代价是工作区一路涨到十几 GB。

**节奏**：每批收尾（提交、推、CI 绿）之后跑一次不带参数的看一眼；超过 5 GB 就 `--clean`。
它只是一份缓存，清掉不丢任何东西——真正的产物是 APK（`/workspace/NMoi-Agent-debug.apk`）与库里的数据。

## 5. 还有哪些是"真产物、别乱删"

- `target/debug/examples/`（约 700 MB）：`--all-targets` 会把 `provider_smoke` /
  `compress_smoke` / `tool_smoke` 都编出来，冒烟脚本用的就是它们；`cargo clean` 一起清。
- `target/debug/deps/` 里同一个 crate 会有**多个 hash 的副本**（换了 feature 或工具链留下的），
  cargo 不会回收它们。这类也是 `cargo clean` 一并解决，不要按名字挑。
## 6. 当前这份 APK 是哪来的（每次拉了新的就更新这一段）

```text
路径      /workspace/NMoi-Agent-debug.apk
字节      32,239,158
sha256    45f9e5ad4a2d867eb742c691c7da068d（前 32）
commit    10ab56e（fix(route): RouteCodec.decodeOne 改块体（表达式体里不能 return））
CI run   53289472013（ci，workflow_dispatch，version_name=1.1，未发布）
发布包    /workspace/NMoi-Agent-release.apk（R8 开 + 资源缩小，D635/D638；非 debuggable、同签名）
          19,427,172 / b734a12f0aea1eebeb1e73cdf1bf88cf / 同一 run 的 nmoi-release-apk
version   versionName = "1.1" / versionCode = 1（构建时可填 -PversionName / -PversionCode）
schema    v28（D632：turn_requests 表）
七样      classes.dex / assets/notices/LICENSE / assets/notices/LICENSES/Apache-2.0.txt /
          assets/notices/LICENSES/MIT-deepseek-tokenizer.txt / lib/arm64-v8a/libnmoi_ffi.so /
          assets/tokenizers/builtin-1017.json / assets/model-data/models.snapshot.json 都在；
          `cmp` 与下载件一致（32,239,158 / 45f9e5ad；release 19,427,172 / b734a12f）
快照      assets/model-data/models.snapshot.json：**构建期现抓**（D525）
词表      assets/tokenizers/builtin-1017.json 在包里
许可      assets/notices/LICENSES/MIT-deepseek-tokenizer.txt 在包里；
          assets/notices/LICENSES/MIT-onnxruntime.txt 在包里
JNI       .so 里 `Java_com_nmoi_agent_ui_NativeBridge_*` 数到 **127**，用
          `scripts/check_jni_symbols.sh <so>` 对过，127 个声明全在、0 个 MISSING
ABI       `lib/` 只有 `arm64-v8a`（`abiFilters` 过滤，D637）
资源      release 开了 `isShrinkResources`（D638）：`res/pj.xml`（应用图标）在包里
签名      1a29737e0241cba15f2e89d17731d22d176ecc32ef4250b77eafd249f80daaa4（未变）
权限      照旧（D546–D610 没动 manifest）
          INTERNET / ACCESS_NETWORK_STATE / RECORD_AUDIO / POST_NOTIFICATIONS /
          FOREGROUND_SERVICE(+DATA_SYNC) / RECEIVE_BOOT_COMPLETED /
          MANAGE_EXTERNAL_STORAGE(+两个旧版 SD 卡权限带 maxSdkVersion)。

上一份（D649）  32,202,866 / e05039a295bca585ed97b1d2403e6298 / run 53086594224（1.1）
上一份（D648）  32,165,146 / 774bbef98c44b2c1a233cf2f299141e0 / run 53067580540（1.1 发布）
上一份（D648 push） 32,165,938 / dd095b4019dc814bcc9ddb3ca39a6c15 / run 53063851375
上一份（D647）  32,099,478 / 8a9f6b1ec3e3f48eb329e76606077f77 / run 52996047989
上一份（D646）  32,077,862 / c5cbb2df1ebb1f98f0b730e3efca7125 / run 52779371302
上一份（D645）  32,066,962 / 6bb5a474c1ae20d3cac6f9dc73a1bd70 / run 52762530541
上一份（D644）  32,013,898 / b9a0dbe704d237add127ad22b96f69fc / run 52649182851
上一份（D643）  31,942,994 / 9bfa1d6b134f624769856bdedd103c95 / run 52441973637
上一份（D642）  31,942,310 / bb3789ea560e21306609cc1b96a69db0 / run 52432739446
上一份（D641）  31,940,446 / 022717ee1627a45ef29a3d11bdf3bf4d / run 52427809079
上一份（D640）  31,938,170 / b59323cab68d1abe2798962454a40fccd / run 52424900431
上一份（D639）  31,929,954 / bf4bb59edc8c83f54abc3b1e8fed13e4 / run 52413278957
上一份（D638）  31,921,234 / d51dfa25b1e0330555739a89be384054 / run 52384897379
上一份（D637）  31,908,050 / cb8110d9f0d0615eabbaa6badc757a6 / run 52368188855
上一份（D636）  23,437,374 / 74e6ebe39355b135bb251c542ef2b79f / run 52224200409
上一份（D635）  23,435,886 / 66b2470487b8467ff78f911e135058ae / run 52219042260
上一份（D633）  23,436,962 / b6f2ab79c89593c9c553c4321b8eed1 / run 52185542739
上一份（D632）  23,431,446 / e5505c24b5a00dcf2250dcf3dec17a0e / run 52171413824
上一份（D631）  23,425,906 / e8d4756f874e905a5baa3a4c7baf4a3b / run 52167234357
上一份（D630）  23,422,686 / 25dec8add4eb4663cbadaf8b46bae8c8 / run 52164739286
上一份（D629）  23,413,446 / 4c56b17c0aeadf3e4162f4fb9f3ded6 / run 52152519215
上一份（D628）  23,409,838 / 0c717270c3372a6e364eea1081395455 / run 52094822765
上一份（D627）  23,409,250 / 65da1e1a4a8f851be96951878fce97b4 / run 52062540718
上一份（D626）  23,405,762 / b3a2599f1f80891bc656424784efeb3f / run 52037689970
上一份（D625）  23,403,834 / 62b986125ad6115cb1220b180c72bb7d / run 52031050601
上一份（D624）  23,398,578 / f7b17e986a162f5a226662014a29e0d4 / run 52026379178
上一份（version 1.0） 23,383,458 / 62229cfbbd8c0c17a72456078636ea77 / run 52003424868
上一份（D622）  23,372,986 / fc974f359982d890180709ff795bbf7e4a / run 51994176025
上一份（D621）  23,361,938 / 94ed81a57906c87f6145a145892f9f03 / run 51988828351
上一份（D620）  23,344,650 / fcda5e311a71f08b1f43043b3bc0b225 / run 51921304509
上一份（D619）  23,344,642 / 946a912066a0c97a843869aa2c999ce9 / run 51918670468
上一份（D618）  23,344,646 / 0121f52995d792a62f72639feccf6e85 / run 51916040129
上一份（D617）  23,336,454 / 27e7f5391241868b94280af3601950b6 / run 51913323466
上一份（D616）  23,230,678 / 8fce3152a9ca62c99734b8cb5ca5125 / run 51904798892
上一份（D615）  23,222,018 / c4834335314769ea7c4bdbd10c7216d5 / run 51901602897
上一份（D614）  23,221,542 / 2066e7dbec560e24fba06f7ca66d1083 / run 51885654386
上一份（D612）  23,215,474 / c0f6edd7bc39739c9d16f5f450f6e61f / run 51839776162
上一份（D611）  23,215,278 / b268b0c0e15d8b1a0d12c9f85798d6a0 / run 51836056075
上一份（D610）  23,204,430 / bd9ab884719b7d9aa9f8a45b94cb6f34 / run 51723852592
上一份（D609）  23,203,330 / ec7b93782f652b70a5a4519f64e6f792 / run 51718378148
上一份（D608）  23,194,866 / 177f0d47b6a2c0156b7b7856fb230c5f / run 51694954729
上一份（D607）  23,194,638 / f1e949beabf0dc661274182c47eca9c9 / run 51683871548
上一份（D605）  23,193,370 / 532a3b0966590d386fbd42a82cf51ef0 / run 51668695604
上一份（D604）  23,194,442 / ff47372879003693771498334a1096f5 / run 51664312176
上一份（D603）  23,193,642 / d672394f8117e109df07bc173f578201 / run 51661882264
上一份（D602）  23,191,850 / 88cd06d1a30e734ad870e8aed1087dbd / run 51635457640
上一份（D601）  23,191,450 / ae184f3bfdde5917551054eeeae5a0fe / run 51630140595
上一份（D600）  23,190,170 / c968550a83fdc757372d30eb763de42c / run 51519206529
上一份（D598）  23,186,226 / ce66aed8fcdd6a93be5d589db9faa7b2 / run 51510840232
上一份（D597）  23,182,694 / 9ad37f00b371fe5c335a39cce3cd7ad4 / run 51504068899
上一份（D596）  23,172,398 / b2e61050a297c850263791934d42333b / run 51147893565
上一份（D594）  23,153,262 / 0fdb5feb40e61325e022255e5a00f2bc / run 50665687835
上一份（D593）  23,152,686 / fd461bbed839632a8a6b943723054220 / run 50603842206
上一份（D591）  23,136,382 / 5dcd90a3ec4f01ec6d10256c19e8fd0b / run 50550956619
  23,115,166 / eeef7b61b2e00bd9185f17bb49c62a88 / run 50084545726
上一份（D587）  23,122,654 / f9990c17d2acc7418cf567ef2b90c791 / run 49942460775
上一份（D586）  23,118,810 / 19da3c7eb411ac7a1f226d5d0c63fc52 / run 49897293414
上一份（D585）  23,107,986 / 54eb3728e33b26c71009787765043b13 / run 49890980638
上一份（D584）  23,107,746 / 2dc49419f71f0da73bba5101831be389 / run 49883639933
上一份（D583）  23,107,682 / a0a8252e147dc13f94f14cf3e1cae4cb / run 49875161760
上一份（D582）  23,086,234 / fea1e2fcda601538f7ee9a7e0bb8c9c3 / run 49869166884
上一份（D581）  23,055,850 / 377f829f67441b85039572ab088d9915 / run 49861269723
上一份（D580）  23,050,374 / d13b82790170420d102ad4aaa523c503 / run 49850359495
上一份（D579）  23,046,326 / a1bd34773582ca9858d1942fbc563605 / run 49841567871
上一份（D577）  23,046,282 / 46096dc9991610f80a9369ae0e4637c1 / run 49811953506
上一份（D576）  23,004,658 / fdeaf9aa8f82bd11001536d15bb3e337 / run 49684165542
上一份（D575）  22,989,614 / cf8a339483d95b8e4383234ad9ee6f74 / run 49552115732
上一份（D574）  22,958,754 / ee3039ec808ba0fc6a933e4c8332636c / run 49544764680
上一份（D573）  22,955,390 / a38340280162cc1bfd10a2f6d9186f85 / run 49541822216
上一份（D571）  22,944,194 / 930c38e68726a35e39d56404ccf53902 / run 49532101210
上一份（D570）  22,943,254 / ddfc7bd369105deb7a8039eed22234fe / run 49529595257
上一份（D570前）22,935,666 / d64c922ff363ab2163adbaea6b17066d / run 49507602191
上一份（D552）  22,849,158 / 55f291cf5ce6ac03303b50cbfe11d4f6 / run 49012069155
上一份（D551）  22,830,338 / 9e80ea150a8f46ac68325caa6203259b / run 48997425440
上一份（D550）  22,829,774 / ec298147b7ae24f16322d8db13e10cd6 / run 48992590779
上一份（D549）  22,819,950 / 7ec3129e65b4bddd0b7b88fad235d3ab / run 48982494429
上一份（D548）  22,730,366 / 19b2e031ecf50b994cab0222e20b14e9 / run 48972791987
上一份（D547）  22,728,266 / 28e02f0a5aa32105f8d2815a23e67bba / run 48655631930
上一份（D546）  22,708,062 / 41f330a8c75dd67c743b6ed482e1cb9f / run 48641945407
上一份（D545）  22,702,766 / bbe98c6dc02b80d357aa6674caadb83c / run 48626493274
上一份（D544）  22,649,854 / 0296c40277e43099b28bfc7ade9ed767 / run 48609283950
上一份（D543）  22,640,590 / f460f40e6c68823a34d6b37a9cc0df8d / run 48590491558
上一份（D541）  22,623,082 / 30ee8ebff50e2987739587e3236ab2ed / run 48582835155
上一份（D540）  22,559,022 / 79c22883ffe6554807c7fe338e275965 / run 48558774478
上一份（D539）  22,544,714 / 9de79e4378075bca0dc8fc2627b72bb3 / run 48549186203
上一份（D538）  22,539,138 / 893516d04d0ab2afe796a649c4cb809f / run 48541650161
上一份（ca03a48）22,536,654 / a995946a019a53a670820a5d85f614f9 / run 48390535659
上一份（d9059de）22,536,734 / 21322389fc14e0b2208d7e79d1e1b9ab / run 48388761754
上一份（D535）  22,529,686 / 97a71d3207a89cc5dbb85175371aab28 / run 48307265087
再上一份        22,527,198 / 769a62b35258f0a60443be4bfff07534 / D534（run 48253405091，手动压缩）
再上一份    22,520,114 / 6f839c527ba3c2daaf1ba0150804ad7b / D531（run 48148487858，一个工具三个动作）
再上一份    22,495,366 / 3714d07d8362cfb01c4f3d5408561242 / D530（run 48136047662，可按时刻表抽帧）
再上一份    22,486,754 / c15594e890dc473495f63de34c76edc5 / D529（run 48110463970，视频抽帧工具）
再上一份    22,467,346 / 40afa9162a48893fb25c39ae2f7ba96c / D528（run 48032713977，ASR 落地）
再上一份    22,434,546 / d4e4d04de7b366fe6cc41b8f02b0225b / c7bfa22（run 47939755834，D524 第 2 步）
再上一份    22,427,474 / 1dea1e30fec657ab357c8a6804d3d864 / e4dcce3（run 47875586623，D526）
再上一份    22,417,238 / 3e764195fff79fa090b96a3050b4ff54 / a237be7（run 47867581681，D524/D525）
再上一份    22,395,858 / 443db5e0bb48f3dbfa37daea61c18137 / 45a0720（run 47819751877，D522）
再上一份    22,392,002 / c0336c289be700a6336143eb129648a5 / 50e4f45（run 47758348988，D521）
再上一份    22,373,222 / ddc51ce922bb2db7e55f838c83428b8e / 40add8f（run 47697957528，D520）
再上一份    22,349,518 / 63cc9bcac713119938a421998471e01c / f53ac03（run 47691104975，D519）
再上一份    22,337,666 / 9f266f37f7c55ecb626c195fd3e83297 / f4b7ace（run 47685673248，D518）
再上一份    22,332,338 / 8252900134271de3054df21c86821c25 / 40bd481（run 47680054800，D517）
再上一份    22,319,350 / 3926ac7bc14fcf956d01b6cdaceee0f8 / 194a33d（run 47671187933，D516）
再上一份    22,307,194 / 13ce5abfa75e0a7f628a461da097ca13 / 0bc7720（run 47667065286，D515）
再上一份    22,286,362 / 2c2a1e1b155c6f9cce80d3ff1ca8f8db / 75ac448（run 47656356390，D514）
再上一份    22,258,850 / 2db88541b0ba56acb7b07b76c271e49a / ec13f7d（run 47621159069，D513）
再上一份    22,253,978 / ea9928dae4baa7fdfec60861e06f0182 / b32fa6d（run 47554869855，D512）
再上一份    22,247,526 / abd20e492a7bf14148f96b206790a39a / 01b8baa（run 47545482832，D511）
再上一份    22,239,278 / 2c6a4fc81bfb1d30621f26c62a384362 / 0f21531（run 47543591254，D510）
再上一份    22,216,898 / 0e0b8d938db85f8c62b7e4e584259327 / 645df26（run 47506352842，D509）
再上一份    22,198,894 / fed09f3cc4686bdd0c18baff4a94f14f / 36b2c4e（run 47503815081，D508）
再上一份    22,197,442 / d623d3b7df8b9a951b63cf4cee45d7dc / 95645c5（run 47501859033，D507）
再上一份    22,193,102 / 5656aa53fc90e75b45c180f3689ef607 / e8ea832（run 47483103898，D506 注释+文档）
再上一份    22,193,102 / e131e537d0c34d720f8a98394c0fc249 / 4165574（run 47417295994，D506 主体）
再上一份    22,183,958 / cc8e654606f120904769b31fe4874049 / 6ef0c44（run 47392115603，D505）
再上一份    22,082,498 / 414c8361cc6c4c3d3564b8ebf3607660 / c07c32c（run 47347050662，D504 第一步）
再上一份    22,081,186 / dbc4d3b56e0fb2369df65016eb48f0a8 / cb94eed（run 47337582618，D503）
再上一份    22,070,718 / 8608b5055ef45ea9443d9184beae81b2 / 346396a（run 47292379786，D501/D502）
再上一份    22,065,638 / 1720f3299b045585783946b77cdad267 / 147a53a（run 47143415241，D500）
再上一份    22,065,294 / b9c6141811e2ff4d90dc81d69981b831 / 1e46e54（run 47126109401，D497/D498）
再上一份    22,063,438 / 6ff7fdd9eccef6cc06a4f9fe786c7357 / b79a77b（run 47051434197，D496）
再上一份    20,693,593 / 1c91d612319a8f9fe9f4cd7b1bfc7f1d / 16e649b（run 47042468478，D495）
再上一份    20,693,613 / 87dc2901c55c2ec8dcc1bf83a0ebb9df / fb9fcb6（run 47031463339，D494）
再上一份    20,694,353 / 8f370119151c9b070d8fd7afdd8d7df7 / bc05925（run 46917284369，D493）
再上一份    20,647,885 / e1d1031bf9b20588f3601cd9492ed2ce / df17a15（run 46882170702，D492）
再上一份    20,638,029 / 125816a0b181971600d38f8e9c08b42f / 006f842（run 46838271223，D491）
再上一份    20,630,325 / a58f9c74251e3f86e2e9e549e4cd9a71 / 7f10b8d（run 46711288855，D490）
再上一份    20,605,289 / fe4ff38a9115b39e5dc9145dda803b50 / 43b2c4f（run 46675605488，D486–D489）
再上一份    20,590,793 / bd5be7d54caa4d02092574103fbdfe91 / 5810ca4（run 46635154957，D485）
再上一份    20,596,685 / c590538f12effee31bfc9e1a4a9a82d1 / fa85b24（run 46581128616，D484）
再上一份    20,559,805 / f93713713db0690317668d53fdc4444e / aedd9fd（run 46567331712，D482/D483）
再上一份    20,528,621 / db6131f38fcdb024b121dec852ff5da5 / 01152bb（run 46478526431，D481）
再上一份    20,472,281 / 482467e2fa0932ac3ab0449a13b7cf8f / 9f262c7（run 46454641573，D480）
再上一份    20,414,805 / 11078a93a0d6295ba2bc95445f2ac02c / bf3fc38（run 46430687388，D479 收尾）
再上一份    20,413,093 / 05bcf59672de0f0414243ceb54785961 / 97408c8（run 46427237118，D479 主体）
再上一份    20,402,165 / 93cb37e7f05db8aa3eb7df8da5a91dd7 / f913280（run 46415424985，D478）
再上一份    20,377,169 / 0cfab217f872ed5c30bb588b4daba52e / ff6560b（run 46375834336，D470–D477）
再上一份    20,348,589 / 1b75020ef763fc76408127e173910540 / e74bd60（run 46356401050，D470–D476）
再上一份    20,348,433 / a2227a1aaad9185d7ea894f383a0f566 / 81237fd（run 46330074228，D470–D475）
再上一份    20,341,705 / 9e16518fadbcd6dd15820115ee624e75 / 31836fc（run 46299705692，D470–D474）
再上一份    20,333,933 / fcde3935ab43efab067662fe1fa32c9d / 45d47ca（run 46294415687，D470–D473）
再上一份    20,321,853 / 88d6f8572c3a7405923f33f4b338771b / 44e2014（run 46290845132，D470–D472）
再上一份    20,307,925 / d5a468fb21ec2983dcf3ba120afd8a13 / 595c19c（run 46280931482，D470–D471）
再上一份    20,307,945 / 6425622ae8a015a274376735620ae0e6 / 39174d8（run 46279331998，D470–D471）
再上一份    20,112,681 / b2ee6edd1342115121123a311f4af181 / 0bf2afe（run 46187338324，D451）
再上一份    20,057,265 / b052106298c1977b36fa295defe365a4 / f4cf727（run 46181649260，D448–D450）
再上一份    20,052,357 / e62096965f4359485e28af6668ff4a6a / 813eb6a（run 46140298749，D445–D447）
再上一份    20,027,189 / 4fd92de7def5c78c8ae451c1ec0151d1 / 23df69b（run 46121809029，D444）
再上一份    19,981,281 / 1af5d5786955742965c3d452f79422b2 / 2598f80（run 46105128692，D443）
再上一份    19,951,513 / 774be6f8c421950eef2cd419c5ecb816 / f930949（run 46096659911，D442）
再上一份    19,948,029 / 821c938fd761ca3c4171d42a224c2548 / 6529298（run 46088617949，D441）
再上一份    19,947,189 / 683cd59c6d981f29b757d32d53ebada9 / 29c1aa7（run 46029496395，D438）
再上一份    19,908,509 / 2363d55f8e4d272ad3d6c7ca8869d549 / 39e6363（run 45985724232，D437）
再上一份    19,905,417 / 9aa81da987120ef27aed4e709b12fa95 / a7585e6（run 45971588765，D436）
再上一份    19,906,801 / 5f3c7c6527339c9dfe5f160bc1effaaa / 231cd3a（run 45901738649，D434/D435）
再上一份    19,812,997 / 8cec218912837baf1cb0efb048beef29 / e06c6fe（run 45736109901，D433）
再上一份    19,812,845 / b2f531d9a458c696bebaea8d0ce09572 / 127edfb（run 45727619573，D431/D432）
再上一份    19,794,861 / 1416d24636bec4c44bdcd6fd4dab3342 / e3f8db7（run 45716550375，D430）
再上一份    19,789,233 / e95d40096c9805f0c4487e87826e5195 / 4e98ac5（run 45703171369，D429）
再上一份    19,797,165 / cfd5f6d9440e7904394c40d4c671523d / 4e32258（run 45664890099，D428）
再上一份    19,774,525 / 0f7c9bdd146de604c29ff8b22f1cf416 / aeabcb2（run 45629683436，D423–D426）
再上一份    19,772,933 / 27bf2e9d88daa660c5f9c0468e3e0d69 / 95b20a8（run 45626061239，D424 备份入口）
再上一份    19,768,233 / f531de5660572a9662b0c456e6360d43 / 7f59512（run 45620273261，D423–D426）
再上一份    19,665,493 / 224ff143f9c7cf210612bbdf9d4fa551 / 143659a（run 45560116753，D422）
再上一份    19,665,601 / 47cbc22f775d71d5d6714abfd96ceccb / d67a67e（run 45539544352，D421）
再上一份    19,665,821 / b79d8f20f0255d7f6c9553e248f3d3db / 5107bee（run 45528055281，D420）
再上一份    19,681,989 / d68e472343bd10468019936be36482e5 / 6991172（run 45506940667，D417/D418/D419）
再上一份    19,680,805 / 9ed72baf5b0e42cb3753d070545b8bae / 2ce5273（run 45496159428，D417/D418）
再上一份    19,672,761 / 6f547b6f8fc60c188bdf77e64aad215f / 417a499（run 45371865622，D416）
再上一份    19,672,481 / beb9934c34a67763aa4a77d38b260cf1 / edb6581（run 45366390755，D415）
再上一份    19,670,093 / fa08e013d3790a200e63b3c193161415 / 4cf39cd（run 45356829714，D411）
再上一份    19,670,385 / 863a6360d5fd1179f8d17a8475375c2f / bc2450d（run 45346009629，D410）
再上一份    19,670,133 / 3d8a951d53f8d537915e9f68aed32d7e / c917b59（run 45343676341，D409）
再上一份    19,670,165 / 0b0ad6e187a5e91ce196265d564d0c0a / adf8617（run 45341037756，D408）
再上一份    19,669,741 / 53b7bcfd84ca7ccf2aa05bb3d4628763 / e445113（run 45333724943，D407）
再上一份    19,670,021 / 3ef10ab12c4c82a30cdfa34210e0ff74 / 1d2ecc5（run 45326852953，D406）
再上一份    19,669,601 / 6ee830932716c247dade77bf2956b0c5 / b1bd7dc（run 45323662780，D405）
再上一份    19,664,385 / 7569908c7559201f0583e56c92c50132 / 3227e4f（run 45300385738，D402–D404）
再上一份    19,629,033 / a723b55a2a1ffd6e75b2f640b043f816 / 19a5713（run 45250938086，D397–D401）
再上一份    19,558,425 / 96b463cd9f5710d324033e34ce2f26c0 / 158ff0a（run 45140398864，D396）
再上一份    19,459,459 / 8003e6c69845c540d5a7c9a8607daca2 / 46d0716（run 45121958783，D392）
再上一份    19,311,241 / 37aacd999c73bd36b126375e331f9b48 / 154eabb（run 45072570525，D372）
再上一份    19,214,597 / 3f17f5ee27ad0de147cfc5b779822146 / 4fc38f8（run 45016559411，D377）
再上一份    19,214,221 / 80d4c8357c2fed4355da9576d41a3b29 / 65f999e（run 45014651018，D376）
再上一份    19,215,233 / 602225ab5e4ba3d57d18c2347f60f1b1 / 82631fe（run 45009513814，D375）
来源     gh run download <run> -n nmoi-debug-apk  → app-debug.apk
四样核对 classes.dex / assets/notices/LICENSE / assets/notices/LICENSES/Apache-2.0.txt / lib/arm64-v8a/libnmoi_ffi.so

上一份      19,213,329 / f93eb1e8df8fca7702fbb954153a8100 / 3cb892d（run 44963540391，D367）
再上一份    19,209,361 / cb8f9ced2bc3feeb10673daf76a2c402 / 9058665（run 44954775890，D366）
再上一份    19,205,521 / bef63175bb5947cf1202c788c7dda2a5 / d9201b4（run 44951767806，D365）
再上一份    19,191,201 / 0f053453531ee56f262bb6de148d2647 / 6a09aa7（run 44942347185，D364）
再上一份    19,176,781 / d27a8f46b2a9bb8fcd900fcf8209f439 / 386ea04（run 44934962110，D363）
再上一份    19,173,433 / 3b83425d1fcca93cab8873c909a5a0b4 / 675a907（run 44882728158，D362）
再上一份    19,164,985 / 43fe012652edce76698da3ca0030c0c4 / 98068df（run 44874268634，D361）
再上一份    19,160,349 / d7500dc79eaea769cf5e329da22285b1 / ba16b54（run 44870327200，D360）
再上一份    19,156,813 / 8439fa791669b6267f1ca8094e10669a / 5c8230c（run 44807615247，D359 全批）
再上一份    19,156,997 / 86d56d8edc4b9b081d4c4a7a92ffc3a0 / 1ee4bbc（run 44792601156）
再上一份    19,153,461 / 0862d229226f95c7291a3f335a402b29 / 1764322（run 44782264324）
```

**上一份（19,125,921 / a6e46245… / `56c4d1b`）在 D354 之后一直是旧的**，因为 android job
从 D354 起连续红了三次，红在两个地方：

1. `JNI 符号对账`：Kotlin 加了 `external fun`，`.so` 里没有对应的 `Java_*` 包装
   （`jni` feature 本机编不出来——rustc 1.75 不够，只能靠 CI 发现）。
2. `Kotlin 单测`（其实是编译）：`ScrollableDefaults.flingBehavior()` 是 `@Composable`，
   不能在 `remember { }` 里取。本机 kotlinc 没有 Compose 插件，查不到这一类错；
   仓库里那份 `compose-compiler.jar` 是给旧版编译器用的，也用不上。

**教训**：提交之后要点一次 `gh run list` 看结论。本机全绿 ≠ CI 绿：JNI 与 Compose 上下文
这两类检查只有 CI 有。拿包之前先确认「这一份对应的 run 是绿的」，否则装上去的是旧代码，
所有性能观察都白做。

## 7. CI 分成两份：`verify.yml` 与 `ci.yml`（D498）

用户 2026-12-03 定：**本地不再跑 cargo / rustc / clippy / 测试**（设备性能要留给别的事）。
所以"改完有没有编过"只在 CI 有答案，而 CI 按**改了什么**分流：

| 提交里有什么 | `verify.yml` | `ci.yml` |
|---|---|---|
| `**/*.rs`、`Cargo.*`、`data/**`、`scripts/**` | 跑（fmt / clippy×2 / test×2 / leak / msrv） | 跑（.so 变了，包要重打） |
| Kotlin / assets / 资源 | 不跑 | 跑（编译 Kotlin、出 APK、逐样对账） |
| `**.md`、`notes/**` | 不跑 | **不跑** |

两条要点：

- `LICENSES/**` **不能**进 `paths-ignore`：它要进 `assets/notices`，改动必须重打一次包。
- `clippy-msrv` 钉 1.75 且阻塞——它替代的正是以前本机那条 `cargo clippy -- -D warnings`
  （本机只有 1.75）。`clippy-stable` 继续建议性，新 lint 看一眼就好。

本机只剩两种动作：`rustfmt <文件>`（单文件格式化，不经过 cargo）、`python3 scripts/check_*.py`
（纯文本对账）。真要看编译结果，推上去等结论。

## 8. 三份 workflow 各自跑什么（D499）

| 文件 | 跑什么 | 大约多久 |
|---|---|---|
| `verify.yml` | rustfmt、clippy 1.75（阻塞）、clippy stable（建议性）、test ubuntu/windows、leak、msrv | 5–8 分钟 |
| `android-check.yml` | 6 条源码对账（几秒）+ Kotlin 编译 + 单测 | 2–3 分钟 |
| `ci.yml` | cargo ndk 编 .so、gradle 打 APK、JNI 符号 / 声明 / 图标 / 四件运行时 / 包名对账 | 8–10 分钟 |

判断该看哪一份：改的是 `.rs` → `verify`；改的是 `.kt` / 资源 → `android-check`；
要看包 → `ci`。三份都有 `workflow_dispatch`，可以手动点。

三份都带 `concurrency: cancel-in-progress`（按分支）。连着推几次时只留最新那一轮。
