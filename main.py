import hashlib
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

from fastapi import FastAPI, File, Header, UploadFile
from fastapi.responses import FileResponse, JSONResponse

app = FastAPI(title="apHack Render Backend (amazon-photos)", version="1.8.0")

STORAGE_ROOT = Path(os.getenv("STORAGE_DIR", "/tmp/aphack_storage"))
FILES_DIR = STORAGE_ROOT / "files"
INDEX_PATH = STORAGE_ROOT / "index.json"
API_TOKEN = os.getenv("APHACK_API_TOKEN", "").strip()
SUBPROCESS_TIMEOUT = int(os.getenv("APHACK_SUBPROCESS_TIMEOUT", "300"))

FILES_DIR.mkdir(parents=True, exist_ok=True)
STORAGE_ROOT.mkdir(parents=True, exist_ok=True)


def build_cookies() -> Dict[str, str]:
    raw_json = os.getenv("APHACK_AMAZON_COOKIES_JSON", "").strip()
    if raw_json:
        parsed = json.loads(raw_json)
        if isinstance(parsed, dict):
            return {str(k): str(v) for k, v in parsed.items() if str(v).strip()}

    cookies: Dict[str, str] = {}
    session_id = os.getenv("AMAZON_SESSION_ID", "").strip()
    if session_id:
        cookies["session-id"] = session_id

    for key in ("ubid_main", "at_main", "ubid-acbde", "at-acbde", "ubid-acbco", "at-acbco"):
        val = os.getenv(f"AMAZON_COOKIE_{key.replace('-', '_')}", "").strip()
        if val:
            cookies[key] = val

    return cookies


def load_index() -> Dict[str, Any]:
    if not INDEX_PATH.exists():
        return {"by_md5": {}, "by_id": {}}
    try:
        return json.loads(INDEX_PATH.read_text(encoding="utf-8"))
    except Exception:
        return {"by_md5": {}, "by_id": {}}


def save_index(data: Dict[str, Any]) -> None:
    INDEX_PATH.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")


def check_auth(authorization: Optional[str]) -> bool:
    if not API_TOKEN:
        return True
    if not authorization:
        return False
    token = authorization.replace("Bearer ", "", 1).strip()
    return token == API_TOKEN


def extract_node_ids_from_result(result: Any, filename: str) -> List[str]:
    ids: List[str] = []
    if result is None:
        return ids

    if isinstance(result, list):
        for row in result:
            if isinstance(row, dict):
                row_name = str(row.get("name", ""))
                nid = str(row.get("id", "")).strip()
                if nid and (not row_name or row_name == filename or len(result) == 1) and nid not in ids:
                    ids.append(nid)

    if isinstance(result, dict):
        for k in ("id", "nodeId", "node_id"):
            v = str(result.get(k, "")).strip()
            if v and v not in ids:
                ids.append(v)
        info = result.get("info")
        if isinstance(info, dict):
            for v in info.get("nodeIds", []) or []:
                s = str(v).strip()
                if s and s not in ids:
                    ids.append(s)

    return ids


def _subprocess_env(cookies: Dict[str, str]) -> Dict[str, str]:
    env = os.environ.copy()
    env["APHACK_RUNTIME_COOKIES_JSON"] = json.dumps(cookies)
    return env


def _run_amazon_upload_subprocess(upload_dir: str, cookies: Dict[str, str]) -> Any:
    code = """
import json, os, sys
from amazon_photos import AmazonPhotos

cookies = json.loads(os.environ["APHACK_RUNTIME_COOKIES_JSON"])
upload_dir = sys.argv[1]
ap = AmazonPhotos(cookies=cookies)
res = ap.upload(upload_dir)
if hasattr(res, "to_dict"):
    data = res.to_dict(orient="records")
else:
    data = res
print("__RESULT_JSON__" + json.dumps(data, default=str))
"""
    proc = subprocess.run(
        [sys.executable, "-c", code, upload_dir],
        env=_subprocess_env(cookies),
        capture_output=True,
        text=True,
        timeout=SUBPROCESS_TIMEOUT,
    )
    if proc.returncode != 0:
        err_msg = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"Subprocess exit {proc.returncode}: {err_msg}")

    for line in (proc.stdout or "").splitlines():
        if line.startswith("__RESULT_JSON__"):
            return json.loads(line[len("__RESULT_JSON__"):])

    raise RuntimeError(f"Keine Ergebniszeile im Subprocess-Output: {(proc.stdout or '').strip()}")


def _run_amazon_download_subprocess(node_id: str, target_dir: str, cookies: Dict[str, str]) -> None:
    code = """
import json, os, sys
from amazon_photos import AmazonPhotos

cookies = json.loads(os.environ["APHACK_RUNTIME_COOKIES_JSON"])
node_id = sys.argv[1]
target_dir = sys.argv[2]
ap = AmazonPhotos(cookies=cookies)
ap.download([node_id], target_dir=target_dir)
"""
    proc = subprocess.run(
        [sys.executable, "-c", code, node_id, target_dir],
        env=_subprocess_env(cookies),
        capture_output=True,
        text=True,
        timeout=SUBPROCESS_TIMEOUT,
    )
    if proc.returncode != 0:
        err_msg = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"Subprocess exit {proc.returncode}: {err_msg}")


@app.get("/health")
def health() -> Dict[str, Any]:
    return {
        "status": "ok",
        "amazon_cookies_configured": bool(build_cookies()),
    }


@app.post("/upload")
async def upload_png(
    file: UploadFile = File(...),
    authorization: Optional[str] = Header(default=None),
):
    if not check_auth(authorization):
        return JSONResponse(status_code=401, content={"detail": "Unauthorized"})

    content = await file.read()
    md5_hex = hashlib.md5(content).hexdigest()
    filename = Path(file.filename or "rgb_upload_0000.png").name

    index = load_index()
    by_md5: Dict[str, Dict[str, str]] = index.get("by_md5", {})
    by_id: Dict[str, Dict[str, str]] = index.get("by_id", {})

    if md5_hex in by_md5:
        existing_id = by_md5[md5_hex]["id"]
        return JSONResponse(
            status_code=409,
            content={
                "error": "MD5_DUPLICATE",
                "info": {"nodeIds": [existing_id]},
                "id": existing_id,
                "name": filename,
            },
        )

    cookies = build_cookies()
    if not cookies:
        return JSONResponse(
            status_code=502,
            content={"detail": "Keine Amazon-Cookies in den Render-Umgebungsvariablen gesetzt."},
        )

    try:
        with tempfile.TemporaryDirectory(prefix="aphack_up_") as tmp_dir:
            upload_dir = Path(tmp_dir) / "batch"
            upload_dir.mkdir(parents=True, exist_ok=True)
            tmp_file = upload_dir / filename
            tmp_file.write_bytes(content)
            upload_res = _run_amazon_upload_subprocess(str(upload_dir), cookies)

        node_ids = extract_node_ids_from_result(upload_res, filename)
        if not node_ids:
            return JSONResponse(
                status_code=502,
                content={
                    "detail": f"AmazonPhotos.upload() hat keine Node-ID zurückgegeben. Rückgabe: {repr(upload_res)}"
                },
            )

        primary_id = node_ids[0]
        cached_path = FILES_DIR / f"{primary_id}.png"
        cached_path.write_bytes(content)

        record = {
            "id": primary_id,
            "name": filename,
            "md5": md5_hex,
        }
        by_md5[md5_hex] = record
        by_id[primary_id] = record
        index["by_md5"] = by_md5
        index["by_id"] = by_id
        save_index(index)

        return JSONResponse(
            status_code=200,
            content={
                "id": primary_id,
                "name": filename,
                "info": {"nodeIds": node_ids},
            },
        )
    except Exception as ex:
        print(f"[ERROR] upload_png failed: {type(ex).__name__}: {ex}", flush=True)
        return JSONResponse(
            status_code=502,
            content={"detail": f"Amazon-Upload fehlgeschlagen ({type(ex).__name__}): {ex}"},
        )


@app.get("/download/{node_id}")
async def download_png(
    node_id: str,
    authorization: Optional[str] = Header(default=None),
):
    if not check_auth(authorization):
        return JSONResponse(status_code=401, content={"detail": "Unauthorized"})

    clean_id = Path(node_id).name
    index = load_index()
    record = index.get("by_id", {}).get(clean_id)
    download_name = record["name"] if record and record.get("name") else f"{clean_id}.png"
    cached_path = FILES_DIR / f"{clean_id}.png"

    if cached_path.exists():
        return FileResponse(
            path=str(cached_path),
            media_type="image/png",
            filename=download_name,
        )

    cookies = build_cookies()
    if not cookies:
        return JSONResponse(
            status_code=502,
            content={"detail": "Keine Amazon-Cookies in den Render-Umgebungsvariablen gesetzt."},
        )

    try:
        with tempfile.TemporaryDirectory(prefix="aphack_dl_") as tmp_dir:
            _run_amazon_download_subprocess(clean_id, tmp_dir, cookies)

            matches = list(Path(tmp_dir).rglob("*.png"))
            if not matches:
                return JSONResponse(status_code=404, content={"detail": "Datei bei Amazon nicht gefunden"})
            cached_path.write_bytes(matches[0].read_bytes())

        return FileResponse(
            path=str(cached_path),
            media_type="image/png",
            filename=download_name,
        )
    except Exception as ex:
        print(f"[ERROR] download_png failed: {type(ex).__name__}: {ex}", flush=True)
        return JSONResponse(
            status_code=502,
            content={"detail": f"Amazon-Download fehlgeschlagen ({type(ex).__name__}): {ex}"},
        )
