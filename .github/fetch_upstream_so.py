import json, pathlib, urllib.request, zipfile

dst = pathlib.Path("app/src/main/jniLibs/arm64-v8a")
dst.mkdir(parents=True, exist_ok=True)
keep = ("libkblock.so", "libkconv.so", "libkengine.so", "libkengine_skel_")
api = "https://api.github.com/repos/zhanghaiqing123/Metheus/releases?per_page=5"
req = urllib.request.Request(api, headers={"User-Agent": "metheus-ci"})
try:
    releases = json.loads(urllib.request.urlopen(req, timeout=30).read().decode("utf-8"))
    apk_url = ""
    for rel in releases:
        for a in rel.get("assets", []):
            if a.get("name", "").endswith(".apk"):
                apk_url = a.get("browser_download_url", "")
                break
        if apk_url:
            print("[INFO] 命中上游 Release:", rel.get("tag_name"))
            break
    if apk_url:
        print("[INFO] 下载上游 APK:", apk_url)
        urllib.request.urlretrieve(apk_url, "/tmp/upstream.apk")
        with zipfile.ZipFile("/tmp/upstream.apk") as z:
            for n in sorted(z.namelist()):
                fn = pathlib.Path(n).name
                if n.startswith("lib/arm64-v8a/") and fn.startswith(keep) and n.endswith(".so"):
                    data = z.read(n)
                    (dst / fn).write_bytes(data)
                    print(f"[OK] 提取 {fn} ({len(data)//1024} KB)")
    else:
        print("[WARN] 最近 5 个 Release 中未找到 .apk 资产")
except Exception as e:
    print("[WARN] 拉取上游 APK 失败:", e)
