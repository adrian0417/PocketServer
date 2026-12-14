"""Bloque E fase 4 (1.33.0): fiabilidad/publicación local.

Copia externa guiada sin forzar, ensayo temporal, licencia
Apache-2.0 aplicada, sin remoto,
firma release sin keystore/secreto en repo y migración un nodo.
"""
from __future__ import annotations
import sys, unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive

class BlockETests(unittest.TestCase):
    def test_publication_status_no_remote_apache_license(self):
        with TempDrive() as d:
            self.assertEqual(d.request("GET","/api/reliability",{},auth=False)[0],401)
            status,out=d.request("GET","/api/reliability")
            self.assertEqual(status,200,out)
            self.assertEqual(out["server_version"],"1.35.2")
            pub=out["publication"]
            self.assertTrue(pub["local_only"]); self.assertIsNone(pub["remote"])
            self.assertEqual(pub["license"]["recommended"],"Apache-2.0")
            self.assertEqual(pub["license"]["status"],"chosen")
            self.assertEqual(pub["license"]["spdx"],"Apache-2.0")
            self.assertTrue(pub["license"]["imposed"])
            self.assertTrue(pub["release_signing"]["prepared"])
            self.assertFalse(pub["release_signing"]["keystore_in_repo"])
            self.assertFalse(pub["release_signing"]["secret_in_repo"])
            self.assertTrue(out["restore"]["temporal_only"])
            self.assertTrue(out["migration"]["single_node_verified"])
            self.assertFalse(out["migration"]["contains_secret"])
            self.assertIn("Ensayar",out["external_copy"]["steps"][-1])
    def test_migration_export_verify_single_node(self):
        with TempDrive() as d:
            d.upload(name="a.txt",content=b"hola"*100)
            status,man=d.request("GET","/api/reliability/migration/export")
            self.assertEqual(status,200,man)
            status,out=d.request("POST","/api/reliability/migration/import/verify",man)
            self.assertEqual(status,200,out)
            self.assertTrue(out.get("verified") or out.get("ok") or out.get("valid"),out)
if __name__=="__main__": unittest.main()
