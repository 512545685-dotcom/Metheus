# 本地 8081 接口使用说明

> 适用于本 fork（`dev.kroma.open.hex`）。上游 Kroma 没有这个接口。
> [English summary at the bottom](#english-summary)

App 启动后会在本机回环地址开一个 HTTP 服务：

```
http://127.0.0.1:8081
```

- 默认只绑定 `127.0.0.1`（本机）；打开 **设置 → 局域网内其它设备也能连接**（pref `api_lan`）后监听 `0.0.0.0`，同一 Wi-Fi 下别的设备也能连（无密码）；
- 默认端口 **8081**，可在 **设置 → 接口端口**（pref `api_port`，1024–65535）修改，保存后自动重启服务；**所有端点（含 ComfyUI 兼容端点）都跟随这个端口**；
- 所有响应带 `Access-Control-Allow-Origin: *`，`OPTIONS` 预检返回 204（允许 `GET, POST, OPTIONS` 和任意请求头），浏览器页面可直接调用；
- 生成复用 App 的生成流程，参数没给时用 App 当前设置。

## 1. 前提

1. App 至少打开过一次（接口依赖主界面实例）；
2. 进程活着——App 在后台可以，但被划掉/系统回收后接口会返回 `Kroma is not running`；
3. 建议打开 **设置 → 用 1×1 小窗保活**，避免 ColorOS 等系统把进程冻住；
4. 8081 没有被别的 App 占用（例如 Local Dream），被占时在设置里换端口。

## 2. 端点

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/`、`/health`、`/status` | 状态 JSON |
| GET | `/props` | App 当前参数 |
| POST | `/generate` | 生图，SSE 流式返回（§3、§4） |
| GET | `/last.png` | 上一张生成结果（PNG 原图） |
| POST | `/prompt`、`/interrupt`、`/queue` | ComfyUI 兼容（§6） |
| GET | `/history`、`/history/{id}`、`/view`、`/queue`、`/system_stats`、`/object_info` | ComfyUI 兼容（§6） |
| OPTIONS | 任意 | 204 + CORS 头 |

### `/status`

```json
{
  "status": "ok",
  "app": "Metheus-Qing",
  "version": "0.13.2-hex.50",
  "port": 8081,
  "lan": false,
  "activity": true,
  "busy": false,
  "generating": false
}
```

### `/props`

```json
{
  "model": "anima",
  "steps": 10,
  "width": 1024,
  "height": 1024
}
```

`model` 是 App 当前模型 id；`steps` 读界面步数滑块的实时值；`width`/`height` 是 App 当前尺寸。

## 3. `POST /generate`

请求体（JSON）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `prompt` | string | 必填 |
| `steps` | int | 不传/0 用 App 当前值 |
| `seed` | long | 不传随机 |
| `width` + `height` | int | 同时给才生效；不传用 App 当前尺寸 |
| `size` | int | 正方形边长（256–2048） |
| `model` | string | `krea` / `anima` / `moss` / `klein` / `klein9` / `zimage` / `sdxl`；不传用 App 当前模型 |
| `loras` | array | 可选。`["名"]`（强度 100）或 `[{"name":"名","pct":80}]`；**不传则继承 App 当前加载的 LoRA** |
| `aspect_ratio` | string | 如 `"9:16"`；App 的七个常用比例用其档位尺寸，其它按长边 1344、16 的倍数换算 |
| `sampler` / `scheduler` | string | **只对本次生效**（不改 App 设置）。sampler：`turbo8`/`turbo4`（仅 MOSS）、`er_sde`、`euler`、`euler_ancestral`、`dpmpp_2m`、`dpmpp_2m_sde`、`res_multistep`、`uni_pc`；scheduler：`simple`、`karras`、`linear`、`exponential`、`normal`、`sgm_uniform`、`beta`。写错忽略 |
| `negative_prompt` / `negative` | string | 负向提示词（别名二者都认，`negative_prompt` 优先）；没给用 App 的负向词（扩展设置） |
| `cfg` | number | 只对本次生效的 CFG（>0）；没给用 App 的 CFG |
| `resolution_sum` | int | 1024–4096、64 的倍数；App 端会再校验。见下面的「提示词比例识别」 |
| `format` | string | `"jpeg"` = complete 的 `image` 是 JPEG base64（并带 `"img":"jpeg"`）；不传 = 裸 RGB base64（旧行为） |

尺寸写法优先级：**提示词里的比例**（需 App 端开关，见下）> `width`+`height` > `aspect_ratio` > `size` > App 当前分辨率。

**极简**：只给 `prompt`，其余全部继承 App 当前设置。不认识的字段（`denoise_strength`、`show_diffusion_process` 等）一律忽略；`loras`、`negative_prompt`、`cfg` 等给了才对本张生效（出图后清掉，不改 App 设置）。

### 提示词比例识别与 `resolution_sum`

App 尺寸卡里有 **「按提示词里的比例出图」开关**（默认关）与 **「分辨率和」滑块**（1024–4096，默认 2048）。

- 开关**关闭**（默认）：提示词里的比例、请求里的 `resolution_sum` 都**不生效**，一切按原有逻辑。
- 开关**打开**：从提示词（原文）里找比例，只认白名单 `1:1、1:2、2:1、2:3、3:2、3:4、4:3、4:5、5:4、9:16、16:9、21:9、9:21`，写法支持 `:` `：` `比`（两侧可空格）；多个取最后一个；`12:30` 这类时间/日期不认。
  - 有比例：本次宽高 = 该比例 + 分辨率和算出（宽高 64 的倍数、比例优先、和允许最多多 128）。2048+9:16 → 768×1344，3072+16:9 → 1984×1152。
  - 分辨率和优先级：请求的 `resolution_sum`（有效时）> App 滑块 > 2048。
  - 比例优先级：**提示词比例 > 请求的 `aspect_ratio` > App 当前比例**。只对这张图生效，不改 App 保存的设置。
  - 宽高仍会过模型上限（单边 ≤2048、面积 cap、SDXL 适配等），以响应里的为准。

示例：

```bash
curl -N -s -X POST http://127.0.0.1:8081/generate \
  -H 'Content-Type: application/json' \
  -d '{"prompt":"1girl, solo, cherry blossoms"}'
```

## 4. 响应（SSE）

`Content-Type: text/event-stream`，每条 `data: <json>`，事件之间空行。服务端每 500ms 轮询一次进度；30 分钟没出图返回 `error: timeout after 30 minutes`。开头的第一条固定是 `{"type":"progress","step":0,"total_steps":N,"percent":0}`。

### phase（阶段变化 / 细节变化时推送）

```json
{"type":"phase","phase":"encoding","detail":"12/32"}
```

`phase` 取值：`queued`（已入队）、`encoding`（编码，`detail` 为 `d/32` 逐层进度；MOSS 的文本精修也在这一步）、`modulations`（Anima 调制准备，带步数）、`sampling`（采样去噪）、`decoding`（VAE 解码 / 放大 / 保存）。`phase` 或 `detail` 任一变化就推一条。

### progress（每 500ms）

```json
{"type":"progress","step":4,"total_steps":10,"percent":40,"phase":"sampling","detail":""}
```

`phase`/`detail` 与最近一次 phase 事件同源；`step`/`total_steps` 是当前模型的去噪步数（Anima/Krea/MOSS/Klein/ZImage/SDXL 各自口径）。

### complete

```json
{"type":"complete","image":"<base64>","width":768,"height":1344,"seed":123456,
 "generation_time_ms":26017,"img":"jpeg","app_seconds":19.3,
 "text_encoder_s":7.4,"refiner_s":0.5,"dit_s":8.5,"vae_s":2.8,"prompt_tokens":24}
```

- **`image` 默认是裸 RGB**：每像素 3 字节，逐行排列，无 alpha、无行填充。1024×1024 对应 base64 长度约 4,194,304 字符。
- 请求带 `"format":"jpeg"` 时 `image` 是 JPEG 的 base64（小约 10 倍），并带 `"img":"jpeg"`。
- `generation_time_ms` 计到**图片写盘完成**；`app_seconds` / `text_encoder_s` / `refiner_s` / `dit_s` / `vae_s` / `prompt_tokens` 是与 App 图片信息面板同口径的阶段耗时（`hex.18+`）。
- 注意 `seed`：返回的是**请求里给的 seed**；请求没给时是 `0`（实际随机种子不回传，脚本侧只能存请求值）。

### error

```json
{"type":"error","message":"..."}
```

## 5. 只收提示词模式（App 设置：正面 / 负面两个开关）

设置 → 接口区：「只接收正面提示词」`api_prompt_pos_only` 与「只接收负面提示词」`api_prompt_neg_only`（热生效；旧的 `api_prompt_only=true` 视作两个都开）。对 `/generate` 与 ComfyUI `/prompt` 都生效。

| 正面 | 负面 | 行为 |
|---|---|---|
| 关 | 关 | 极简兼容：支持范围内的字段给了就用、没给用 App 当前值 |
| 开 | 关 | 只从端口取**正面提示词**（`prompt` / ComfyUI `KSampler.positive` 的 `CLIPTextEncode.text`）；负向词与其它全部参数用 App 当前设置 |
| 开 | 开 | 端口取正面 + 负面（`negative_prompt`/`negative` 或 ComfyUI `KSampler.negative` 的文本）；其余全部用 App 当前设置 |
| 关 | 开 | 不允许：负面开关在正面关闭时禁用（只接收负面不能单独打开） |

正面开着时，其余字段（`model/steps/seed/width/height/size/aspect_ratio/resolution_sum/sampler/scheduler/cfg/loras/denoise_strength/show_diffusion_process` 等）**一律忽略**，全部按 App 内当前设置：当前模型、步数滑块、尺寸/比例（含「按提示词里的比例」开关）、种子框（空=随机）、当前 LoRA、采样器/调度器/shift/CFG/负向词（扩展设置那套）。

例外：`format` 是返回编码（rgb/jpeg），始终生效，不影响出图结果。

极简模式当前支持字段：`prompt`、`negative_prompt`/`negative`、`steps`、`seed`、`width`+`height`、`size`、`aspect_ratio`、`resolution_sum`、`model`、`loras`、`sampler`、`scheduler`、`cfg`、`format`（`negative_prompt`/`cfg` 自 0.13.2-hex.47 起才接）。

## 6. ComfyUI 简单工作流兼容（同一端口）

端口跟随设置里的接口端口（默认 8081；`api_lan` 同样作用于这些端点）。只接受 **API-format 的 txt2img 简单图**，当成参数容器解析，**不执行节点图**。

> **强烈建议**：在 ComfyUI 插件/客户端里把 App 的 **「只接收正面提示词」** 打开（设置 → 接口区）。打开后 `/prompt` 只读取工作流里的正面文本（若「只接收负面提示词」也开，则再读负面文本），**不再采用工作流里的模型/尺寸/步数/采样器/CLIP/VAE/denoise 等任何参数**，全部按 App 内当前设置来——这样不同插件各自拼的模板差异、写死的尺寸步数采样器都不会把 App 的模型跑坏或出废图。需要端口也提供负面词时再开「只接收负面提示词」（不能单独开）。
>
> **已实测可用的客户端**（均走 ComfyUI 简易/简单模式，直接连手机 8081）：
> - **栢宝绘 ST-BaiBai-Image**（Simple 模式，Checkpoint / Flux / Anima / MOSS 四个简易模板；模型列表、VAE/CLIP 占位、采样器、LoRA 列表均能拉取）
> - **小白X LittleWhiteBox**（简单模式，内置 CheckpointLoaderSimple 工作流；输出节点 `SaveImage` / `PreviewImage` 都接受；`/history` 全量轮询、`/view` 取图正常）
>
> 这两个客户端里**必须**这样填连接（否则连不上）：
> - 地址：`http://127.0.0.1:8081`（**必须是 http，不能是 https**；8081 是明文 HTTP，https 会 TLS 握手失败出现 `Failed to fetch` / 连接超时）；端口随 App 设置里的接口端口改；
> - 超时：≥ `10000` 毫秒（小白X 自身下限 10000ms，建议 `120000`）；
> - 连接方式：`浏览器直连`（我们的响应已带 CORS 头，`OPTIONS` 预检已支持）。

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/prompt` | 收 `{"prompt": {节点图}, "client_id": "..."}`，校验入队后立即返回 `{"prompt_id":"…","number":N,"node_errors":{}}` |
| GET | `/history/{prompt_id}` | 未完成返回 `{}`；完成返回 `{id: {prompt, outputs, status}}` |
| GET | `/history` | 全部历史（最多 64 条） |
| GET | `/view?filename=…&subfolder=&type=output` | 返回 PNG（filename 来自 outputs） |
| POST | `/interrupt` | 停止当前任务并清空排队（被清的 prompt 记为中断）。body 可带 `{"prompt_id":"…"}`：只中断该任务（不匹配则不动） |
| POST | `/queue` | body `{"delete":["prompt_id",…]}` 摘除排队中的任务（正在跑的那个用 `/interrupt`） |
| GET | `/queue` | `{"queue_running": […], "queue_pending": […]}` |
| GET | `/system_stats` | 最小桩 |
| GET | `/object_info` | 白名单节点描述 + 下拉候选：模型（本机可画图的）、LoRA（已装）、采样器/调度器；VAE/CLIP/GGUF 给非空占位名（App 无文件级选择，解析时忽略）。供 ST-BaiBai-Image 等插件的 ComfyUI 简易模式配置页拉取 |

**工作流白名单**（优先 `SaveImage`，没有则用 `PreviewImage`；沿输出节点反向追踪，断开的孤点忽略）：`CheckpointLoaderSimple` / `UNETLoader` / `UnetLoaderGGUF`（模型链可套 `LoraLoader`、`LoraLoaderModelOnly`、`ModelSamplingAuraFlow`）、`CLIPTextEncode`×2（正向可套 `FluxGuidance`）、`EmptyLatentImage` / `EmptySD3LatentImage` / `EmptyFlux2LatentImage`、`KSampler`、`VAEDecode`、`SaveImage` / `PreviewImage`；`VAELoader`、`CLIPLoader`、`DualCLIPLoader` 的文件名不解析（用 App 内置）。链上出现任何其它节点 → HTTP 400 + ComfyUI 风格 `error` + `node_errors`（节点 id / class_type / 原因）。

参数映射：

- 文本：`KSampler.positive` / `negative` → `CLIPTextEncode.text`
- 尺寸：`EmptyLatentImage.width/height`；`batch_size` 只接受 1
- `steps` / `seed` / `cfg`：`KSampler` 对应输入
- `sampler_name`：`euler`、`euler_ancestral`、`dpmpp_2m`、`dpmpp_2m_sde`、`res_multistep`、`uni_pc` 原样，`lcm` → `euler`；不认识 → 回退 App 配置
- `scheduler`：`simple`/`karras`/`linear`/`exponential`/`normal`/`sgm_uniform`/`beta`；不认识 → 回退 App 配置
- `denoise` 只接受 ≈1.0（img2img 返回不支持）
- `ckpt_name`：关键词映射 `sdxl` / `klein` / `klein9` / `zimage` / `moss` / `anima` / `krea`，认不出来用 App 当前模型
- LoRA：工作流里的 `LoraLoader` / `LoraLoaderModelOnly` 按 `lora_name` 匹配 App 该模型的 LoRA 目录（命中则按 `strength_model×100` 挂上，否则忽略）；没有 LoRA 节点时用 App 当前挂载

执行：`/prompt` 立即返回；App 内部 FIFO 串行（一次一张，和界面 / `/generate` 共用一把锁；pending 上限 32）。`/generate` 忙时仍返回 `busy` 错误。只收提示词模式（正面开关）打开时，`/prompt` 只取正/负文本（提取完即返回，不再校验模型链/尺寸/denoise/batch）；**本地生成与端口调用都会照常触发 App 的提示词模板关键词展开、提示词内比例识别，以及 MOSS 的 LoRA 激活词自动挂载**（请求显式给了 LoRA 时优先用显式列表）。

### 哪些返回是「糊弄客户端/脚本」的占位值

这些字段只是为了过插件表单校验 / 兼容 ComfyUI 协议形状，**不代表 App 里真有对应文件或功能**：

| 返回项 | 说明 |
|---|---|
| `/object_info` 的 `VAELoader.vae_name` | 固定占位 `flux2-vae_small.safetensors`；不是真实文件列表，选哪个都被忽略（用 App 内置 VAE） |
| `/object_info` 的 `CLIPLoader.clip_name` / `DualCLIPLoader.clip_name1/2` | 占位 `qwen_3.5_vl.safetensors`、`qwen_2.5_vl.safetensors`、`t5xxl_fp16.safetensors`、`clip_l.safetensors`；解析时忽略（用 App 内置文本编码器） |
| `/object_info` 的 `UnetLoaderGGUF.unet_name` | 占位 `<模型id>.gguf`（如 `moss.gguf`），App 不读 GGUF 文件；靠名字里的模型关键词映射回 App 模型 |
| `/object_info` 的 `LoraLoader.lora_name` | 真实已装 LoRA 名（按目录名）；一个都没装时给占位 `kroma-lora.safetensors` |
| `/object_info` 的节点 schema | 白名单节点的最小描述（`input.required` / `output` 等）；App 不执行节点图，只沿白名单链解析参数 |
| `/system_stats` | 只有形状：`python_version`/`pytorch_version` 为 `-`，`devices[0].type=cpu`、显存全 0，`comfyui_version` 是 `Metheus-Qing-<版本>`——只供连接测试通过 |
| `/queue` 条目 | 五元组 `[number, prompt_id, {}, {}, []]`：`prompt` / `extra_data` / `outputs_to_execute` 都是空对象/空数组占位，只用序号和 prompt_id 判断排队/在跑 |
| `/history` 的 `prompt` 字段 | `[number, prompt_id, {}, {}, []]` 占位（不是原工作流）；`messages` 只有一条最小 `execution_success` / `execution_error`；`outputs.<节点id>.images[0]` 给 `filename`（subfolder 空、type output） |
| `/prompt` 的 `number` | App 自己的递增序号，不保证等于 ComfyUI 队列号 |
| `/view` 的 `filename` | App 历史目录里的 PNG 文件名（不是 ComfyUI 输出目录） |
| `/generate` 的 `complete.seed` | 请求里的 seed；没给时回 `0`（实际随机种子不在这条里） |

```bash
curl -s -X POST http://127.0.0.1:8081/prompt -H 'Content-Type: application/json' -d '{"prompt": {
 "1": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "sdxl"}},
 "2": {"class_type": "CLIPTextEncode", "inputs": {"text": "a cat", "clip": ["1", 1]}},
 "3": {"class_type": "CLIPTextEncode", "inputs": {"text": "", "clip": ["1", 1]}},
 "4": {"class_type": "EmptyLatentImage", "inputs": {"width": 1024, "height": 1024, "batch_size": 1}},
 "5": {"class_type": "KSampler", "inputs": {"seed": 42, "steps": 20, "cfg": 7, "sampler_name": "euler", "scheduler": "simple", "denoise": 1,
       "model": ["1", 0], "positive": ["2", 0], "negative": ["3", 0], "latent_image": ["4", 0]}},
 "6": {"class_type": "VAEDecode", "inputs": {"samples": ["5", 0], "vae": ["1", 2]}},
 "7": {"class_type": "SaveImage", "inputs": {"images": ["6", 0], "filename_prefix": "Kroma"}}
}}'
# → {"prompt_id":"…","number":1,"node_errors":{}}
curl -s http://127.0.0.1:8081/history/<prompt_id>
curl -s -o out.png "http://127.0.0.1:8081/view?filename=<outputs 里的 filename>&type=output"
```

## 7. 示例代码

### 7.1 存成 PNG（Python，纯标准库）

```python
import base64, json, struct, zlib, urllib.request

def save_png(path, rgb, w, h):
    raw = b''.join(b'\x00' + rgb[y*w*3:(y+1)*w*3] for y in range(h))
    def chunk(t, d):
        c = t + d
        return struct.pack('>I', len(d)) + c + struct.pack('>I', zlib.crc32(c) & 0xffffffff)
    png = (b'\x89PNG\r\n\x1a\n'
           + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(raw))
           + chunk(b'IEND', b''))
    open(path, 'wb').write(png)

req = urllib.request.Request(
    'http://127.0.0.1:8081/generate',
    data=json.dumps({"prompt": "1girl, solo, cherry blossoms"}).encode(),
    headers={'Content-Type': 'application/json'})
with urllib.request.urlopen(req, timeout=1800) as r:
    for line in r:
        line = line.decode('utf-8').strip()
        if not line.startswith('data: '):
            continue
        ev = json.loads(line[6:])
        if ev['type'] == 'progress':
            print(f"\r{ev['percent']:3d}%", end='', flush=True)
        elif ev['type'] == 'complete':
            save_png('out.png', base64.b64decode(ev['image']), ev['width'], ev['height'])
            print(f"\ndone: {ev['width']}x{ev['height']} seed={ev['seed']}")
        elif ev['type'] == 'error':
            print('\nerror:', ev['message'])
```

### 7.2 浏览器（JS，canvas 还原）

```js
const r = await fetch('http://127.0.0.1:8081/generate', {
  method: 'POST',
  headers: {'Content-Type': 'application/json'},
  body: JSON.stringify({prompt: '1girl, solo'})
});
const rd = r.body.getReader(), dec = new TextDecoder();
let buf = '';
for (;;) {
  const {done, value} = await rd.read();
  if (done) break;
  buf += dec.decode(value, {stream: true});
  const lines = buf.split('\n'); buf = lines.pop();
  for (const line of lines) {
    if (!line.startsWith('data: ')) continue;
    const ev = JSON.parse(line.slice(6));
    if (ev.type === 'complete') {
      const bin = atob(ev.image), arr = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
      const cv = document.createElement('canvas');
      cv.width = ev.width; cv.height = ev.height;
      const cx = cv.getContext('2d');
      const img = cx.createImageData(ev.width, ev.height);
      for (let k = 0; k < ev.width * ev.height; k++) {
        img.data[k*4]   = arr[k*3];
        img.data[k*4+1] = arr[k*3+1];
        img.data[k*4+2] = arr[k*3+2];
        img.data[k*4+3] = 255;
      }
      cx.putImageData(img, 0, 0);
      document.body.appendChild(cv);
    }
  }
}
```

## 8. 并发

**同一时间只跑一个任务**：接口与界面生成共用一把锁。忙时 `/generate` 直接返回：

```json
{"type":"error","message":"busy: another generation is running"}
```

调用方应串行，或先用 `/status` 的 `busy` 判断。

## 9. 排错

| 现象 | 原因 / 处理 |
|---|---|
| `connection refused` | App 没运行，或服务没起来（重新打开 App） |
| `Kroma is not running` | 界面被销毁/进程被回收，先打开 App |
| `busy` | 有生成在跑，等结束 |
| 一直无数据 | 模型加载中/排队，客户端超时设长（≥30 分钟） |
| 尺寸不对 | 超出模型限制时按 App 规则修正，以 `complete` 返回的宽高为准 |
| 端口被占用 | 设置 → 接口端口，换一个 |
| 小白X/栢宝绘「测试连接超时」 | 地址填成 http（不是 https）；超时填 ≥10000（建议 120000）并保存 |
| 小白X/栢宝绘「Failed to fetch」 | 同上；或浏览器直连被拦（确认页面是 http、我们带 CORS） |
| ComfyUI 插件报 node_errors | 工作流不在白名单（见 §6）或含复杂节点；改用简易模式，并建议打开「只接收正面提示词」 |

## 10. 与其它实现的差异

| | LocalDream / HexAnima | 本接口 |
|---|---|---|
| 端口 | 8081 | 8081（可改） |
| `image` | 裸 RGB base64 | 同 |
| 额外 | — | `/props`、`/last.png` |
| 参数继承 | 部分 | 没给就用 App 当前值 |

---

## English summary

A local HTTP API for this fork: `http://127.0.0.1:8081` (configurable in Settings).

- `GET /status`, `GET /props`, `GET /last.png`
- `POST /generate` with JSON `{prompt, negative_prompt?, steps?, seed?, width?, height?, size?, model?, aspect_ratio?, resolution_sum?, cfg?, sampler?, scheduler?, loras?, format?}` → SSE
  (`phase` / `progress` / `complete` / `error`); only `prompt` is required, everything else falls back to the app's current settings
- Prompt-only switches (Settings → local API): `Only the positive prompt from the port` (`api_prompt_pos_only`) and `Only the negative prompt from the port too` (`api_prompt_neg_only`, needs the positive one). With the positive switch on, all other request/workflow parameters are ignored and the app's own settings are used. **Strongly recommended for ComfyUI clients.**
- ComfyUI subset on the same port: `POST /prompt`, `GET /history`, `GET /history/{id}`, `GET /view`, `POST /interrupt` (optional `prompt_id`), `POST /queue` (`delete`), `GET /queue`, `GET /system_stats`, `GET /object_info`
  — simple txt2img workflows only (CheckpointLoaderSimple / UNETLoader / UnetLoaderGGUF / LoraLoader(ModelOnly) / ModelSamplingAuraFlow / CLIPTextEncode ×2 / FluxGuidance / EmptyLatentImage / EmptySD3LatentImage / EmptyFlux2LatentImage / KSampler / VAEDecode / SaveImage / PreviewImage)
- Tested clients: ST-BaiBai-Image (simple mode) and LittleWhiteBox (simple mode). Use `http://127.0.0.1:8081` (plain HTTP, not https) and a timeout of at least 10000 ms.
- Placeholder values only meant to satisfy client validation: `/object_info` VAE / CLIP / GGUF names and the fallback LoRA name, `/system_stats` fields, `/queue` entry payloads, `/history` `prompt`/`messages`, `/prompt` `number`, `/view` filename. The app does not execute node graphs; it only parses the whitelisted chain. `complete.seed` is the request's seed, or 0 when none was sent.
- `complete.image` is **raw RGB** (3 bytes per pixel, no alpha), like LocalDream; `/last.png` serves the PNG file
- One generation at a time; the app must have been opened once and its process must be alive (enable the 1×1 keep-alive window)
