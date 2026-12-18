"""SQLite-only smoke test; does not replace Android Room migration validation.

Historical columns are transcribed from InventoryEntities.kt at v1 a5304941,
v2 ac88bcab, v3 aba4f053, v4 13947614, v5 de1dc3dc. The unchanged scan table
and index DDL are pinned to the compiler export (checked against those sources).
Kotlin constructor defaults are not SQL defaults. Check values written by each
migration separately from schema shape.
"""
import json
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[2]
DB = ROOT / "app/src/main/java/com/shelfpulse/ai/data/db/ShelfPulseDatabase.kt"
SCHEMA = ROOT / "app/schemas/com.shelfpulse.ai.data.db.ShelfPulseDatabase/6.json"

SESSION_COLUMNS = (
    ("id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL", "timestamp INTEGER NOT NULL",
     "shelfLocation TEXT NOT NULL", "totalCount INTEGER NOT NULL",
     "operatorNotes TEXT NOT NULL", "mode TEXT NOT NULL"),
    ("rawBoxCount INTEGER NOT NULL", "mergedBoxCount INTEGER NOT NULL",
     "tileCount INTEGER NOT NULL", "durationMs INTEGER NOT NULL"),
    ("barcode TEXT", "productName TEXT", "expectedStock INTEGER", "unitPrice REAL"),
    ("syncStatus TEXT NOT NULL", "lastSyncedAt INTEGER"),
    ("photoPath TEXT",),
)
CATALOG = """CREATE TABLE product_catalog (
    barcode TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, brand TEXT NOT NULL,
    expectedStock INTEGER NOT NULL, unitPrice REAL NOT NULL, updatedAt INTEGER NOT NULL
)"""
TABLES = ("inventory_sessions", "shelf_scan_records", "product_catalog")
SQL_CALL = re.compile(r'execSQL\(\s*(?:"""(.*?)"""\.trimIndent\(\)|"([^"\n]*)")\s*\)', re.S)
BLOCK = re.compile(r'val MIGRATION_(\d)_(\d) = (.*?)(?=\n\s*val MIGRATION_|\n\s*fun getInstance)', re.S)


def migration_sql():
    source = DB.read_text(encoding="utf-8")
    result = {}
    for start, end, body in BLOCK.findall(source):
        assert int(end) == int(start) + 1, (start, end)
        statements = [triple or single for triple, single in SQL_CALL.findall(body)]
        assert statements and len(statements) == body.count("execSQL("), start
        result[int(start)] = statements
    assert sorted(result) == [1, 2, 3, 4, 5]
    return result


def open_memory():
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys=ON")
    return db


def compiler_ddl(db, entities):
    for entity in entities:
        for statement in (entity["createSql"], *(i["createSql"] for i in entity["indices"])):
            db.execute(statement.replace("${TABLE_NAME}", entity["tableName"]))


def shape(db, table):
    columns = {name: (kind, required, pk)
               for _, name, kind, required, _default, pk in db.execute(f"PRAGMA table_info({table})")}
    indices = {name: (unique, tuple(info[2] for info in db.execute(f"PRAGMA index_info({name})")))
               for _, name, unique, _, _ in db.execute(f"PRAGMA index_list({table})")}
    foreign_keys = list(db.execute(f"PRAGMA foreign_key_list({table})"))
    return columns, indices, foreign_keys


def seed_historical(db, scan, version):
    if version not in range(1, 6):
        raise ValueError("Expected a historical schema version from 1 to 5")
    cols = ", ".join(c for group in SESSION_COLUMNS[:version] for c in group)
    db.execute(f"CREATE TABLE inventory_sessions ({cols})")
    compiler_ddl(db, scan)
    if version >= 3:
        db.execute(CATALOG)
        seed_catalog(db)
    values = session_values(version)
    placeholders = ", ".join("?" for _ in values)
    db.execute(f"INSERT INTO inventory_sessions ({', '.join(values)}) VALUES ({placeholders})",
               tuple(values.values()))
    db.execute("INSERT INTO shelf_scan_records VALUES (9,7,0.1,0.2,0.3,0.4,0.9,0,21,1,'SKU-1',X'0102')")
    db.execute(f"PRAGMA user_version={version}")
    return values


def session_values(version):
    values = dict(id=7, timestamp=1234, shelfLocation="Synthetic", totalCount=11,
                  operatorNotes="Keep me", mode="PHOTO")
    if version >= 2:
        values.update(rawBoxCount=14, mergedBoxCount=11, tileCount=4, durationMs=120)
    if version >= 3:
        values.update(barcode="SKU-1", productName="Synthetic item",
                      expectedStock=12, unitPrice=3.5)
    if version >= 4:
        values.update(syncStatus="SYNCED", lastSyncedAt=4567)
    if version >= 5:
        values.update(photoPath="synthetic/photo.jpg")
    return values


def seed_catalog(db):
    db.execute("INSERT INTO product_catalog VALUES (?, ?, ?, ?, ?, ?)",
               ("SKU-1", "Synthetic item", "Test", 12, 3.5, 1234))


def seed_chained(db, scan, version, migrations):
    if version not in range(2, 6):
        raise ValueError("Expected a historical upgrade target from 2 to 5")
    seed_historical(db, scan, 1)
    for step in range(1, version):
        for statement in migrations[step]:
            db.execute(statement)
        db.execute(f"PRAGMA user_version={step + 1}")
    values = session_values(version)
    fields = {key: value for key, value in values.items() if key != "id"}
    assignments = ", ".join(f"{key} = ?" for key in fields)
    db.execute(f"UPDATE inventory_sessions SET {assignments} WHERE id = ?", (*fields.values(), values["id"]))
    if version >= 3:
        seed_catalog(db)
    return values


def column_default(db, name):
    return next(row[4] for row in db.execute("PRAGMA table_info(inventory_sessions)") if row[1] == name)


def fixture_cases():
    return [(v, False) for v in range(1, 6)] + [(v, True) for v in range(2, 6)]


def emit_android_fixtures(output_dir):
    """Write only synthetic historical databases. Do not apply migrations here."""
    from contextlib import closing
    output_dir.mkdir(parents=True, exist_ok=False)
    entities = json.loads(SCHEMA.read_text(encoding="utf-8"))["database"]["entities"]
    scan = [entity for entity in entities if entity["tableName"] == "shelf_scan_records"]
    if len(scan) != 1:
        raise RuntimeError("Expected exactly one scan table")
    migrations = migration_sql()
    for version, chained in fixture_cases():
        suffix = "-chained" if chained else ""
        with closing(sqlite3.connect(output_dir / f"room-v{version}{suffix}.db")) as db:
            db.execute("PRAGMA foreign_keys=ON")
            with db:
                if chained:
                    seed_chained(db, scan, version, migrations)
                else:
                    seed_historical(db, scan, version)
                assert db.execute("PRAGMA user_version").fetchone() == (version,)
                assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)


class MigrationSqlSmoke(unittest.TestCase):
    def test_five_historical_starts_preserve_rows_to_v6(self):
        from contextlib import closing
        entities = json.loads(SCHEMA.read_text(encoding="utf-8"))["database"]["entities"]
        migrations = migration_sql()
        with closing(open_memory()) as fresh:
            compiler_ddl(fresh, entities)
            expected = {table: shape(fresh, table) for table in TABLES}
        scan = [entity for entity in entities if entity["tableName"] == "shelf_scan_records"]
        self.assertEqual(len(scan), 1)
        for version, chained in fixture_cases():
            with self.subTest(version=version, chained=chained), closing(open_memory()) as db:
                if chained:
                    values = seed_chained(db, scan, version, migrations)
                else:
                    values = seed_historical(db, scan, version)
                self.assertEqual(db.execute("PRAGMA user_version").fetchone(), (version,))
                if version >= 2:
                    self.assertEqual(column_default(db, "rawBoxCount"), "0" if chained else None)
                if version >= 4:
                    self.assertEqual(column_default(db, "syncStatus"), "'LOCAL_ONLY'" if chained else None)
                for step in range(version, 6):
                    for statement in migrations[step]:
                        db.execute(statement)
                self.assertEqual({table: shape(db, table) for table in TABLES}, expected)
                values.setdefault("rawBoxCount", 0)
                values.setdefault("mergedBoxCount", 0)
                values.setdefault("tileCount", 0)
                values.setdefault("durationMs", 0)
                for name in ("barcode", "productName", "expectedStock", "unitPrice", "lastSyncedAt", "photoPath"):
                    values.setdefault(name, None)
                values.setdefault("syncStatus", "LOCAL_ONLY")
                values["depthMultiplier"] = 1
                self.assertEqual(db.execute(f"SELECT {', '.join(values)} FROM inventory_sessions").fetchall(),
                                 [tuple(values.values())])
                self.assertEqual(db.execute("SELECT id,sessionId,skuId,embeddingBlob FROM shelf_scan_records").fetchall(),
                                 [(9, 7, "SKU-1", b"\x01\x02")])
                self.assertEqual(db.execute("SELECT * FROM product_catalog").fetchall(),
                                 [("SKU-1", "Synthetic item", "Test", 12, 3.5, 1234)] if version >= 3 else [])
                self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
                db.execute("DELETE FROM inventory_sessions WHERE id=7")
                self.assertEqual(db.execute("SELECT count(*) FROM shelf_scan_records").fetchone(), (0,))


if __name__ == "__main__":
    import sys
    if len(sys.argv) == 3 and sys.argv[1] == '--emit-android-fixtures':
        emit_android_fixtures(Path(sys.argv[2]))
    else:
        unittest.main()
