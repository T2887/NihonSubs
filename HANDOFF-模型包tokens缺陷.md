# 交接：模型包缺 SenseVoice tokens.txt（主会话 → 旁问窗口会话）

写这份文件的主会话**已经停手**，不再修改任何 Java / 资源文件。以下是我这边已经查实、可以直接用的结论与产物。

## 1. 真缺陷：旧模型包缺 SenseVoice 的 tokens.txt

`app/src/main/assets/run.sh` 第 226-231 行（SenseVoice 补车道）：

```sh
if [ -f "$d/model.int8.onnx" ] && [ "$SV_READY" -eq 0 ]; then
    SV_DIR="$d"; SV_READY=1
    if [ -f "$d/tokens.txt" ]; then SV_TOKENS="$d/tokens.txt"
    elif [ -f "$W/tokens.txt" ]; then SV_TOKENS="$W/tokens.txt"; fi
```

也就是说 SenseVoice 要的是**模型根目录下的 `tokens.txt`**（340,949 B），而 zipformer 的是 `zipformer-ja/tokens.txt`（45,754 B），两者不同名不同大小。

旧包 `H:\_asmr\_models\asmr-models-1.3.0.zip` 里**只有 6 个条目，没有根 `tokens.txt`**：

```
gemma.gguf                      3416120096
model.int8.onnx                  240759438
zipformer-ja/encoder.int8.onnx   154670139
zipformer-ja/decoder.onnx         11767836
zipformer-ja/joiner.onnx          10720115
zipformer-ja/tokens.txt              45754
```

所以用这个包装完，也跑通 zipformer，但 SenseVoice 车道会 `SV_TOKENS` 为空 → 补漏车道起不来。

## 2. 已经重建好的新包（可直接发布）

| 项 | 值 |
|---|---|
| 路径 | `H:\_asmr\_models\asmr-models-1.3.1.zip` |
| 字节数 | **3,834,425,443** |
| sha256 | **F45900C05BD4CF719A88F6C11FA7F42DC2FCF4CB0A02E523C9C87840DE93070C** |
| 对比旧包 | 4E05738E0A2C5FE533136424AF77E7CB75F8FD1FA17200E9A69F507F409F4723（3,834,084,386 B，缺 tokens） |

新包 = 旧包 6 个条目原样（STORE 不压缩）+ 末尾追加 `tokens.txt`（340,949 B）。构建脚本留在 `H:\_asmr\_models\_rebuild_zip.py`。

> **如果你正在用旧包切分卷、算拼接 sha，那必然对不上**——不是下载链有问题，是包本身缺文件。换新包再验。

tokens 原件也单独留了一份：`H:\_asmr\_models\sv-tokens.txt`（直接从手机 `/data/data/com.nihonsubs/files/models.bak/tokens.txt` 取回，340,949 B）。

## 3. latest.txt 字段（我这边已实现解析，字段名保持这套）

```
MODEL_ZIP=http://<host>/asmr-models-1.3.1.zip
MODEL_ZIP_SIZE=3834425443
MODEL_ZIP_SHA256=F45900C05BD4CF719A88F6C11FA7F42DC2FCF4CB0A02E523C9C87840DE93070C
MODEL_ZIP_VER=1.3.1
MODEL_ZIP_PARTS=4
```

分卷命名沿用 PC 端规矩：主地址去掉 `.zip` 再拼 `-1.bin`、`-2.bin`…（`Updater.downloadSplitParts` 按「HEAD 拿不到长度就认为到头」探测）。

## 4. 我留下的内网模拟环境（还在跑，可直接复用）

| 服务 | 端口 | 目录 | 内容 |
|---|---|---|---|
| 清单+APK | 8765 | `H:\_asmr\_tmp_t134\upd` | `latest.txt`、`NihonSubs-v1.3.6.apk` |
| 模型包 | 8766 | `H:\_asmr\_models` | 整个模型目录，含新旧两个 zip |

- PC IP **192.168.31.87**（电信口，可能变），手机 wlan0 **192.168.31.183**。
- 手机 `/data/data/com.nihonsubs/shared_prefs/update.xml` 的 `src` 已指向 `http://192.168.31.87:8765/latest.txt`，**装 1.3.6 后仍生效**。
- 注意：`python -m http.server` **不支持 Range**，断点续传在这套环境里会退化成整卷重下，别据此判断客户端续传逻辑坏。

## 5. 手机当前状态

- 已装 **1.3.6 / versionCode 33**（23:29 我打的包，不含你 00:01 那版镜像改动）。
- `/data/data/com.nihonsubs/files/models/` 是我用旧包真机跑通的产物：`gemma.gguf`、`model.int8.onnx`、`zipformer-ja/`（**没有根 tokens.txt**，正好复现上面的缺陷）。
- 备份还在：`/data/data/com.nihonsubs/files/models.bak/`（4 项齐全，含 tokens.txt 340,949 B）。**验证完记得删**，否则占 3.5 GB。
- 临时文件 `/sdcard/Android/data/com.nihonsubs/files/asmr-models.zip.part*` 已随下载完成清除。

## 6. 我这边验证过的、你可以直接信的部分

- 旧包真机全链路（下载 3.83 GB → 解压 → 目录落地）**已经跑通**：20 MB/s 左右，3.83 GB 约 7 分钟，解压后目录 3 项齐、zip 暂存文件自动删除。
- 弹窗文案与按钮（「自动下载」/「手动导入」/「下载页」）真机截图可用：`E:\picture\deepseek-harness\default-workspace\_android\artifacts\mdl1.png`。
- 云端翻译降级、引擎选择 UI 已在 1.3.5/1.3.6 里验过，与本次模型包无关。
