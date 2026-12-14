"""v1.11.0: GET /api/files/live-hashes para liberar espacio seguro.

Contrato: scope drive, una entrada por sha256 con alguna fila viva
(la papelera no cuenta), orden sha256 ASC con cursor opaco y limit
por defecto 500 acotado a [1, 1000]. Cada entrada es exactamente
{sha256, size, favorite, taken_at, backup_confirmed,
object_verified}, sin ids/nombres/rutas. object_verified solo es
true si un objeto referenciado por una copia viva existe como
archivo regular con el tamaño registrado; en caso contrario la
entrada va marcada false y el cliente debe ignorarla.
backup_confirmed exige backup confirmado (backup_items ->
backups.confirmed_at por hash, o backed_up_at en una copia viva);
un paquete sin confirmar no cuenta.
"""
from __future__ import annotations

import hashlib
import json
import sqlite3
import sys
import unittest
import uuid
from pathlib import Path
from urllib.parse import urlencode

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_security import full_request, pair  # noqa: E402
from test_server import TempDrive  # noqa: E402

ENTRY_KEYS = {"sha256", "size", "favorite", "taken_at",
              "backup_confirmed", "object_verified"}


def add_file(drive, *, name="foto.jpg", content=b"contenido",
             sha256=None, size=None, object_bytes="same",
             object_path=None, favorite=0, taken_at=None,
             deleted_at=None, backed_up_at=None):
    """Inserta una fila de archivo y, salvo object_bytes=None, su
    objeto físico. object_bytes='same' escribe ``content``; bytes
    escribe eso (tamaño distinto); None no escribe nada (ausente)."""
    sha256 = sha256 or hashlib.sha256(content).hexdigest()
    size = len(content) if size is None else size
    if object_path is None:
        object_path = (drive.config.objects_dir / sha256[:2]
                       / sha256[2:4] / sha256)
    object_path = Path(object_path)
    if object_bytes == "same":
        object_bytes = content
    if object_bytes is not None:
        object_path.parent.mkdir(parents=True, exist_ok=True)
        object_path.write_bytes(object_bytes)
    file_id = str(uuid.uuid4())
    conn = sqlite3.connect(drive.config.db_path)
    try:
        conn.execute(
            """INSERT INTO files(id,name,folder,folder_id,mime,size,sha256,
                   object_path,thumb_path,preview_path,status,created_at,
                   updated_at,taken_at,taken_source,favorite,backed_up_at,
                   deleted_at)
               VALUES(?,?,?,NULL,'image/jpeg',?,?,?,NULL,NULL,'stored',
                      1700000000,1700000000,?,NULL,?,?,?)""",
            (file_id, name, "Pictures/Camera", size, sha256,
             str(object_path), taken_at, favorite, backed_up_at,
             deleted_at),
        )
        conn.commit()
    finally:
        conn.close()
    return {"id": file_id, "sha256": sha256, "size": size,
            "object_path": object_path}


def add_backup(drive, file_ids, *, confirmed_at):
    backup_id = str(uuid.uuid4())
    conn = sqlite3.connect(drive.config.db_path)
    try:
        conn.execute(
            """INSERT INTO backups(id,filename,package_path,
                   package_sha256,size,file_count,created_at,confirmed_at)
               VALUES(?,?,?,?,?,?,1700000000,?)""",
            (backup_id, f"backup-{backup_id}.tar.gz", "/no/existe.tar.gz",
             "0" * 64, 1, len(file_ids), confirmed_at),
        )
        conn.executemany(
            "INSERT INTO backup_items(backup_id,file_id) VALUES(?,?)",
            [(backup_id, file_id) for file_id in file_ids],
        )
        conn.commit()
    finally:
        conn.close()
    return backup_id


def get_hashes(drive, **params):
    query = f"?{urlencode(params)}" if params else ""
    status, payload = drive.request(
        "GET", f"/api/files/live-hashes{query}")
    assert status == 200, payload
    return payload


def by_sha(payload):
    return {entry["sha256"]: entry for entry in payload["hashes"]}


class LiveHashesTests(unittest.TestCase):
    def test_empty_drive_and_health_version(self):
        with TempDrive() as d:
            self.assertEqual(get_hashes(d),
                             {"hashes": [], "next_cursor": None})
            status, health = d.request("GET", "/health", auth=False)
            self.assertEqual((status, health["version"]), (200, "1.34.0"))

    def test_live_included_trashed_absent_excluded_no_names_or_paths(self):
        with TempDrive() as d:
            live = add_file(d, name="secreta.jpg", content=b"vivo",
                            favorite=1, taken_at=1700000100)
            # Copia deduplicada viva del mismo hash: una sola entrada,
            # favorite=alguna, taken_at=máximo no nulo.
            add_file(d, name="copia.jpg", content=b"vivo",
                     object_path=live["object_path"], taken_at=1700000200)
            # Solo en papelera: excluido aunque el objeto exista.
            trashed = add_file(d, name="papelera.jpg", content=b"borrado",
                               favorite=1, taken_at=1700000300,
                               deleted_at=1700000400)
            # Vivo + copia en papelera favorita/más reciente: la
            # papelera no contamina los agregados del hash vivo.
            mixed = add_file(d, name="mixta.jpg", content=b"mixto",
                             taken_at=1700000050)
            add_file(d, name="mixta-papelera.jpg", content=b"mixto",
                     object_path=mixed["object_path"], favorite=1,
                     taken_at=1700000999, deleted_at=1700000400)
            absent_sha = hashlib.sha256(b"nunca subido").hexdigest()

            payload = get_hashes(d)
            entries = by_sha(payload)
            self.assertIsNone(payload["next_cursor"])
            self.assertEqual(set(entries), {live["sha256"], mixed["sha256"]})
            self.assertNotIn(trashed["sha256"], entries)
            self.assertNotIn(absent_sha, entries)
            self.assertEqual(entries[live["sha256"]], {
                "sha256": live["sha256"], "size": 4, "favorite": True,
                "taken_at": 1700000200, "backup_confirmed": False,
                "object_verified": True,
            })
            self.assertEqual(entries[mixed["sha256"]], {
                "sha256": mixed["sha256"], "size": 5, "favorite": False,
                "taken_at": 1700000050, "backup_confirmed": False,
                "object_verified": True,
            })
            for entry in payload["hashes"]:
                self.assertEqual(set(entry), ENTRY_KEYS)
            dumped = json.dumps(payload)
            for leaked in ("secreta.jpg", "copia.jpg", "Pictures",
                           str(d.config.data_dir), "object_path"):
                self.assertNotIn(leaked, dumped)

    def test_object_missing_or_wrong_size_is_not_verified(self):
        with TempDrive() as d:
            missing = add_file(d, content=b"sin objeto", object_bytes=None)
            truncated = add_file(d, content=b"objeto truncado",
                                 object_bytes=b"corto")
            longer = add_file(d, content=b"objeto largo",
                              object_bytes=b"mucho mas largo que el registro")
            # Un directorio en object_path no es un objeto válido.
            directory = add_file(d, content=b"directorio",
                                 object_bytes=None)
            directory["object_path"].parent.mkdir(parents=True,
                                                  exist_ok=True)
            directory["object_path"].mkdir()
            # Copias vivas con tamaños incoherentes: no verificable
            # aunque un objeto coincida con uno de los tamaños.
            incoherent = add_file(d, content=b"incoherente")
            add_file(d, content=b"incoherente", size=999,
                     object_path=incoherent["object_path"])
            # Una copia apunta a una ruta ausente y otra al objeto
            # real: basta un objeto referenciado válido.
            rescued = add_file(d, content=b"rescatado", object_bytes=None)
            add_file(d, content=b"rescatado",
                     object_path=d.config.objects_dir / "otro-objeto")

            entries = by_sha(get_hashes(d))
            for row in (missing, truncated, longer, directory, incoherent):
                self.assertIn(row["sha256"], entries)
                self.assertFalse(entries[row["sha256"]]["object_verified"],
                                 row)
            self.assertTrue(entries[rescued["sha256"]]["object_verified"])
            # El tamaño devuelto es el registrado (mínimo entre copias).
            self.assertEqual(entries[truncated["sha256"]]["size"],
                             len(b"objeto truncado"))
            self.assertEqual(entries[incoherent["sha256"]]["size"],
                             len(b"incoherente"))

    def test_backup_confirmed_semantics(self):
        with TempDrive() as d:
            # Confirmado por hash: la fila incluida es una copia en
            # papelera; la viva actual no lleva backed_up_at.
            confirmed = add_file(d, content=b"confirmado")
            included = add_file(d, content=b"confirmado",
                                object_path=confirmed["object_path"],
                                deleted_at=1700000400)
            add_backup(d, [included["id"]], confirmed_at=1700000500)
            # Paquete creado pero sin confirmar: no cuenta.
            ready = add_file(d, content=b"solo listo")
            add_backup(d, [ready["id"]], confirmed_at=None)
            # Marca backed_up_at sin enlace backup_items (p. ej. la
            # fila incluida se purgó): cuenta como confirmado.
            marked = add_file(d, content=b"marcado",
                              backed_up_at=1700000600)
            # Sin backup alguno.
            plain = add_file(d, content=b"sin backup")

            entries = by_sha(get_hashes(d))
            self.assertTrue(entries[confirmed["sha256"]]["backup_confirmed"])
            self.assertFalse(entries[ready["sha256"]]["backup_confirmed"])
            self.assertTrue(entries[marked["sha256"]]["backup_confirmed"])
            self.assertFalse(entries[plain["sha256"]]["backup_confirmed"])

    def test_backup_confirmed_real_create_then_confirm_flow(self):
        with TempDrive() as d:
            file, _ = d.upload("real.txt", "", b"contenido real")
            self.assertFalse(
                by_sha(get_hashes(d))[file["sha256"]]["backup_confirmed"])
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            # Creado/descargable pero aún sin confirmar: sigue false.
            self.assertFalse(
                by_sha(get_hashes(d))[file["sha256"]]["backup_confirmed"])
            status, confirmed = d.request(
                "POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200, confirmed)
            entry = by_sha(get_hashes(d))[file["sha256"]]
            self.assertTrue(entry["backup_confirmed"])
            self.assertTrue(entry["object_verified"])

    def test_pagination_stable_without_duplicates(self):
        with TempDrive() as d:
            shared = d.config.objects_dir / "compartido"
            shared.parent.mkdir(parents=True, exist_ok=True)
            shared.write_bytes(b"x")
            expected = []
            for i in (70, 10, 40, 20, 60, 30, 50):
                sha = f"{i:064d}"
                add_file(d, sha256=sha, size=1, object_bytes=None,
                         object_path=shared)
                expected.append(sha)
            expected.sort()

            seen, cursor, page_sizes = [], "", []
            while True:
                payload = get_hashes(d, limit=3, cursor=cursor)
                page_sizes.append(len(payload["hashes"]))
                seen.extend(e["sha256"] for e in payload["hashes"])
                cursor = payload["next_cursor"]
                if cursor is None:
                    break
                # Cursor opaco: no es el sha suelto de la página.
                self.assertNotIn(cursor, expected)
            self.assertEqual(page_sizes, [3, 3, 1])
            self.assertEqual(seen, expected)
            self.assertEqual(len(seen), len(set(seen)))

            # limit acotado: 0 -> 1; enorme -> todo en una página.
            self.assertEqual(len(get_hashes(d, limit=0)["hashes"]), 1)
            self.assertIsNone(get_hashes(d, limit=99999)["next_cursor"])
            # Parámetros inválidos: 400, cursor con código estable.
            self.assertEqual(
                d.request("GET", "/api/files/live-hashes?limit=abc")[0], 400)
            status, err = d.request(
                "GET", "/api/files/live-hashes?cursor=no-es-un-cursor")
            self.assertEqual((status, err["code"]), (400, "invalid_cursor"))
            # Un sha suelto tampoco es un cursor válido.
            status, err = d.request(
                "GET", f"/api/files/live-hashes?cursor={expected[0]}")
            self.assertEqual((status, err["code"]), (400, "invalid_cursor"))

    def test_pagination_insert_behind_cursor_not_revisited(self):
        with TempDrive() as d:
            shared = d.config.objects_dir / "compartido"
            shared.parent.mkdir(parents=True, exist_ok=True)
            shared.write_bytes(b"x")
            for i in (10, 20, 30, 40):
                add_file(d, sha256=f"{i:064d}", size=1, object_bytes=None,
                         object_path=shared)
            page1 = get_hashes(d, limit=2)
            self.assertEqual([e["sha256"] for e in page1["hashes"]],
                             [f"{10:064d}", f"{20:064d}"])
            # Alta detrás del cursor (15) y delante (25) entre páginas:
            # sin duplicados; 15 se verá en el siguiente escaneo
            # completo y 25 entra en este.
            for i in (15, 25):
                add_file(d, sha256=f"{i:064d}", size=1, object_bytes=None,
                         object_path=shared)
            page2 = get_hashes(d, limit=2, cursor=page1["next_cursor"])
            page3 = get_hashes(d, limit=2, cursor=page2["next_cursor"])
            self.assertEqual([e["sha256"] for e in page2["hashes"]],
                             [f"{25:064d}", f"{30:064d}"])
            self.assertEqual([e["sha256"] for e in page3["hashes"]],
                             [f"{40:064d}"])
            self.assertIsNone(page3["next_cursor"])

    def test_default_and_max_limit_bounds(self):
        with TempDrive() as d:
            shared = d.config.objects_dir / "compartido"
            shared.parent.mkdir(parents=True, exist_ok=True)
            shared.write_bytes(b"x")
            conn = sqlite3.connect(d.config.db_path)
            try:
                conn.executemany(
                    """INSERT INTO files(id,name,folder,mime,size,sha256,
                           object_path,status,created_at,updated_at,
                           favorite)
                       VALUES(?,?,'','text/plain',1,?,?,'stored',1,1,0)""",
                    [(str(uuid.uuid4()), f"f{i}.txt", f"{i:064d}",
                      str(shared)) for i in range(1001)],
                )
                conn.commit()
            finally:
                conn.close()
            default_page = get_hashes(d)
            self.assertEqual(len(default_page["hashes"]), 500)
            self.assertIsNotNone(default_page["next_cursor"])
            max_page = get_hashes(d, limit=99999)
            self.assertEqual(len(max_page["hashes"]), 1000)
            self.assertIsNotNone(max_page["next_cursor"])
            rest = get_hashes(d, limit=99999, cursor=max_page["next_cursor"])
            self.assertEqual(len(rest["hashes"]), 1)
            self.assertIsNone(rest["next_cursor"])

    def test_auth_401_and_scope_drive(self):
        with TempDrive() as d:
            add_file(d, content=b"protegido")
            self.assertEqual(
                full_request(d, "GET", "/api/files/live-hashes")[0], 401)
            self.assertEqual(
                full_request(d, "GET", "/api/files/live-hashes",
                             token="token-incorrecto")[0], 401)
            # Frase maestra (admin+drive) y token de dispositivo
            # (solo drive) pueden leerlo.
            self.assertEqual(
                full_request(d, "GET", "/api/files/live-hashes",
                             token="test-token")[0], 200)
            paired = pair(d)
            self.assertEqual(
                full_request(d, "GET", "/api/files/live-hashes",
                             token=paired["token"])[0], 200)
            # Credencial válida sin scope drive -> 403.
            conn = sqlite3.connect(d.config.db_path)
            try:
                conn.execute("UPDATE devices SET scopes='admin' WHERE id=?",
                             (paired["device"]["id"],))
                conn.commit()
            finally:
                conn.close()
            status, _h, _b, err = full_request(
                d, "GET", "/api/files/live-hashes", token=paired["token"])
            self.assertEqual((status, err["code"]),
                             (403, "insufficient_scope"))


if __name__ == "__main__":
    unittest.main()
