from __future__ import annotations

import re
import unicodedata

"""Análisis derivado local (1.19.0, bloque C1): helpers puros.

Todo el cómputo pesado (OCR/etiquetado) ocurre en el realme; el
El servidor solo guarda resultados pequeños claveados por
(sha256, kind, algo_version) e indexa texto en FTS5. El hash
perceptual es dHash de 64 bits: barato, determinista y suficiente
para ráfagas/recompresiones con umbral conservador. No sustituye al
SHA-256: los exactos siguen siendo otro grupo (cleanup) y aquí se
agrupa solo entre contenidos distintos.
"""

KINDS = ("phash", "ocr", "labels")
ALGO_VERSIONS = {"phash": "dhash64-v1", "ocr": "mlkit-latin-v1",
                 "labels": "mlkit-label-v1"}
DEFAULT_THRESHOLD = 6
MAX_THRESHOLD = 7  # con 8 bandas, <=7 garantiza una banda limpia


def dhash64(gray_rows) -> int:
    """dHash 64 bits desde una matriz gris de 8 filas x 9 columnas.

    Bit=1 si el píxel es más claro que su vecino derecho. La misma
    definición se implementa en la APK (PerceptualHash.kt) y en el
    backfill del servidor (miniaturas con Pillow si está).
    """
    rows = [list(row) for row in gray_rows]
    if len(rows) != 8 or any(len(r) != 9 for r in rows):
        raise ValueError("dHash necesita una matriz 8x9")
    value = 0
    for row in rows:
        for x in range(8):
            value = (value << 1) | (1 if row[x] > row[x + 1] else 0)
    return value


def phash_hex(value: int) -> str:
    return f"{value & (2**64 - 1):016x}"


def parse_phash(raw) -> int | None:
    if isinstance(raw, int) and not isinstance(raw, bool):
        return raw & (2**64 - 1)
    if isinstance(raw, str) and re.fullmatch(r"[0-9a-fA-F]{16}", raw):
        return int(raw, 16)
    return None


def to_signed64(value: int) -> int:
    value &= 2**64 - 1
    return value - 2**64 if value >= 2**63 else value


def hamming(a: int, b: int) -> int:
    return ((a ^ b) & (2**64 - 1)).bit_count()


def group_similar(items, threshold: int = DEFAULT_THRESHOLD):
    """Agrupa similares con clustering por líder (conservador).

    items: iterable de (key, phash_int). Cada grupo tiene un líder
    (primer miembro) y solo entra quien dista <=threshold DEL LÍDER:
    sin encadenamiento transitivo (A~B, B~C con A lejos de C no
    fusiona escenas distintas; medido en el catálogo real, el
    union-find creaba grupos de 13 con distancia máxima 11).
    Candidatos por cuartos de 16 bits: si la distancia total es
    <=7, algún cuarto difiere en <=1 bit (palomar), así que basta
    buscar líderes por cuarto exacto y vecinos de 1 bit. A 50k eso
    evita el O(n^2) ingenuo. Grupos >=2, orden determinista.
    """
    threshold = max(0, min(int(threshold), MAX_THRESHOLD))
    entries = sorted(items, key=lambda item: str(item[0]))
    radius = threshold // 4
    leaders: list[int] = []          # índices en entries
    groups: list[list] = []          # claves por líder
    buckets: dict[int, list[int]] = {}  # cuarto -> nº de líder
    for idx, (key, value) in enumerate(entries):
        best_leader = None
        best_distance = threshold + 1
        seen: set[int] = set()
        for quarter in range(4):
            quarter_value = (value >> (quarter * 16)) & 0xFFFF
            base = quarter << 16
            variants = [quarter_value]
            if radius >= 1:
                variants.extend(quarter_value ^ (1 << bit)
                                for bit in range(16))
            for variant in variants:
                for leader_no in buckets.get(base | variant, ()):
                    if leader_no in seen:
                        continue
                    seen.add(leader_no)
                    leader_value = entries[leaders[leader_no]][1]
                    distance = (value ^ leader_value).bit_count()
                    if distance < best_distance:
                        best_distance = distance
                        best_leader = leader_no
        if best_leader is not None and best_distance <= threshold:
            groups[best_leader].append(key)
        else:
            leader_no = len(leaders)
            leaders.append(idx)
            groups.append([key])
            for quarter in range(4):
                bucket_key = (quarter << 16) | (
                    (value >> (quarter * 16)) & 0xFFFF)
                buckets.setdefault(bucket_key, []).append(leader_no)
    result = [sorted(keys, key=str) for keys in groups
              if len(keys) > 1]
    result.sort(key=lambda keys: (-len(keys), str(keys[0])))
    return result


def normalize_text(text: str, *, maximum: int = 20000) -> str:
    """Texto OCR saneado para indexar: sin controles, espacios
    colapsados, acotado. Conserva acentos (FTS5 unicode61 los trata
    con remove_diacritics en la tabla)."""
    cleaned = "".join(
        ch if (ch >= " " or ch in "\n\t") else " " for ch in text or "")
    cleaned = re.sub(r"[ \t]+", " ", cleaned)
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned).strip()
    return cleaned[:maximum]


def fold(text: str) -> str:
    """Minúsculas sin diacríticos para comparaciones LIKE de reserva."""
    decomposed = unicodedata.normalize("NFKD", (text or "").lower())
    return "".join(ch for ch in decomposed
                   if not unicodedata.combining(ch))


def fts_match_query(query: str) -> str | None:
    """Consulta FTS5 segura: tokens alfanuméricos con prefijo, AND.

    Nunca interpola sintaxis del usuario (comillas/operadores): cada
    token va entre comillas dobles escapadas y con * de prefijo.
    """
    tokens = re.findall(r"[\wáéíóúüñ]+", query or "", flags=re.UNICODE)
    tokens = [t for t in tokens if len(t) >= 2][:8]
    if not tokens:
        return None
    return " AND ".join(
        '"' + token.replace('"', '""') + '"*' for token in tokens)


# Etiquetas ML Kit (inglés) -> español para búsqueda/UI. Solo las
# frecuentes; el resto se guarda tal cual (sugerida editable). La
# confianza manda: por debajo del umbral no se sugiere nada.
LABEL_ES = {
    "dog": "perro", "cat": "gato", "bird": "pájaro", "horse": "caballo",
    "food": "comida", "dish": "plato", "meal": "comida",
    "beach": "playa", "sea": "mar", "ocean": "océano", "sky": "cielo",
    "cloud": "nube", "sunset": "atardecer", "mountain": "montaña",
    "tree": "árbol", "flower": "flor", "plant": "planta",
    "grass": "hierba", "forest": "bosque", "river": "río",
    "lake": "lago", "snow": "nieve", "car": "coche",
    "bicycle": "bicicleta", "motorcycle": "moto", "boat": "barco",
    "airplane": "avión", "train": "tren", "building": "edificio",
    "house": "casa", "bridge": "puente", "city": "ciudad",
    "street": "calle", "room": "habitación", "kitchen": "cocina",
    "bathroom": "baño", "bedroom": "dormitorio", "table": "mesa",
    "chair": "silla", "sofa": "sofá", "computer": "ordenador",
    "laptop": "portátil", "phone": "teléfono", "camera": "cámara",
    "book": "libro", "document": "documento", "text": "texto",
    "screenshot": "captura", "person": "persona", "people": "gente",
    "child": "niño", "baby": "bebé", "smile": "sonrisa",
    "sport": "deporte", "soccer": "fútbol", "ball": "pelota",
    "music": "música", "guitar": "guitarra", "cake": "pastel",
    "coffee": "café", "drink": "bebida", "fruit": "fruta",
    "vegetable": "verdura", "bread": "pan", "dessert": "postre",
    "nature": "naturaleza", "landscape": "paisaje", "night": "noche",
    "water": "agua", "fire": "fuego", "animal": "animal",
    "pet": "mascota", "fish": "pez", "insect": "insecto",
    "butterfly": "mariposa", "garden": "jardín", "park": "parque",
    "travel": "viaje", "vacation": "vacaciones", "party": "fiesta",
    "wedding": "boda", "christmas": "navidad", "toy": "juguete",
    "clothing": "ropa", "shoe": "zapato", "bag": "bolso",
    "watch": "reloj", "glasses": "gafas", "hat": "gorra",
}

MIN_LABEL_CONFIDENCE = 0.65
MAX_LABELS_PER_FILE = 10


def normalize_label(raw: str) -> str | None:
    text = fold(str(raw or "")).strip()
    text = re.sub(r"[^a-z0-9 ]+", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    if not text or len(text) > 40:
        return None
    return LABEL_ES.get(text, text)
