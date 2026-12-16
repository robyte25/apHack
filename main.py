import asyncio
import hashlib
import inspect
import json
import os
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

from amazon_photos import AmazonPhotos
from fastapi import FastAPI, File, Header, UploadFile
from fastapi.responses import FileResponse, JSONResponse

app = FastAPI(title="apHack Render Backend (amazon-photos)", version="1.4.0")

STORAGE_ROOT = Path(os.getenv("STORAGE_DIR", "/tmp/aphack_storage"))
FILES_DIR = STORAGE_ROOT / "files"
INDEX_PATH = STORAGE_ROOT / "index.json"
API_TOKEN = os.getenv("APHACK_API_TOKEN", "").strip()

FILES_DIR.mkdir(parents=True, exist_ok=True)
STORAGE_ROOT.mkdir(parents=True, exist_ok=True)

_ap_client: Optional[AmazonPhotos] = None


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


def get_amazon_client() -> AmazonPhotos:
    global _ap_client
    if _ap_client is None:
        cookies = build_cookies()
        if not cookies:
            raise RuntimeError("Keine Amazon-Cookies in den Render-Umgebungsvariablen gesetzt.")
        _ap_client = AmazonPhotos(cookies=cookies)
    return _ap_client


def _run_in_fresh_loop(fn, *args, **kwargs) -> Any:
    """Führt einen Aufruf in einem Thread mit eigener Event-Loop aus."""
    loop = asyncio.new_event_loop()
    try:
        asyncio.set_event_loop(loop)
        res = fn(*args, **kwargs)
        if inspect.isawaitable(res):
            return loop.run_until_complete(res)
        return res
    finally:
        asyncio.set_event_loop(None)
        loop.close()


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

    if hasattr(result, "to_dict"):
        try:
            rows = result.to_dict(orient="records")
            for row in rows:
                if not isinstance(row, dict):
                    continue
                row_name = str(row.get("name", ""))
                nid = str(row.get("id", "")).strip()
                if nid and (not row_name or row_name == filename or len(rows) == 1) and nid not in ids:
                    ids.append(nid)
        except Exception:
            pass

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

    try:
        ap = get_amazon_client()
        with tempfile.TemporaryDirectory(prefix="aphack_up_") as tmp_dir:
            tmp_file = Path(tmp_dir) / filename
            tmp_file.write_bytes(content)

            upload_res = await asyncio.to_thread(_run_in_fresh_loop, ap.upload, str(tmp_file))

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

    try:
        ap = get_amazon_client()
        with tempfile.TemporaryDirectory(prefix="aphack_dl_") as tmp_dir:
            await asyncio.to_thread(_run_in_fresh_loop, ap.download, [clean_id], target_dir=tmp_dir)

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
