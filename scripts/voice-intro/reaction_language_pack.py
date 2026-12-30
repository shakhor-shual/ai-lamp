"""Build and load reaction language packs with agent voice templates."""
import argparse
from contextlib import closing
import errno
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import tempfile
from zipfile import BadZipFile, Path as ZipPath, ZIP_DEFLATED, ZipFile, ZipInfo

from reaction_prototype import (
    CLASSIFIERS, HERE, LanguageRules, MYSTYLE_SCHEMA_VERSION, WEIGHTS_FORMAT, desktop_profile,
    desktop_training_paths, export_weights, load_jsonl, load_weights, primary_language,
    seed_examples, validate_style_version,
)

RULES = "rules.json"
STYLE = "MyStyle.json"
STYLE_TEMPLATES = {gender: f"MyStyle.{gender}.json" for gender in ("female", "male")}
TEMPLATE_DIR = HERE / "style-templates"
CORPUS = "train.jsonl"
READY_WEIGHTS = "weights.json.gz"
READY_PACK_FORMAT = "lamp-reaction-ready-pack-v1"
MODEL = "subject"
# Increment when the training algorithm or its settings change.
TRAINING_VERSION = "1"


def build_russian_pack(output, female_style, male_style, *, public=False, ready=False):
    profile = desktop_profile()
    if profile["model"] != MODEL:
        raise ValueError("the desktop and language pack classifiers differ")
    rows = [{"text": text, "intents": [label]}
            for label, texts in seed_examples().items() for text in texts]
    paths = desktop_training_paths(profile)
    if public:
        # These sets were authored as standalone examples and contain no dialogue archive.
        public_sets = {
            "train.ru.jsonl", "social-transitions.ru.jsonl", "depth-contrasts.ru.jsonl",
            "intimacy-transitions.ru.jsonl", "intimacy-initiative.ru.jsonl",
        }
        paths = [path for path in paths if path.name in public_sets]
    for path in paths:
        rows.extend({key: value for key, value in row.items()
                     if not public or key in {"text", "previous_user", "previous_assistant", "intents", "scene"}}
                    for row in load_jsonl(path))
    rules_path = HERE / "voice_language_data" / "ru-rules.json"
    if ready:
        rules = LanguageRules(rules_path)
        classifier = CLASSIFIERS[MODEL](rows, rules=rules)
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / READY_WEIGHTS
            export_weights(path, classifier, MODEL, len(rows), language=rules.language)
            model_data = READY_WEIGHTS, path.read_bytes()
    else:
        model_data = CORPUS, "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows).encode("utf-8")
    templates = []
    for gender, path in (("female", female_style), ("male", male_style)):
        style = json.loads(path.read_text(encoding="utf-8"))
        _validate_style(style, "ru", gender)
        style = {"schemaVersion": MYSTYLE_SCHEMA_VERSION, **style}
        if public:
            for group, phrases in style["phrases"].items():
                style["phrases"][group] = [
                    {**phrase, "ranking": {key: value for key, value in phrase["ranking"].items()
                                           if key not in {"source", "sourceExample"}}}
                    for phrase in phrases
                    if not (group == "general" and phrase["tone"] == "warm"
                            and not phrase["ranking"].get("socialModes"))
                ]
        templates.append((STYLE_TEMPLATES[gender], json.dumps(style, ensure_ascii=False).encode("utf-8")))
    with ZipFile(output, "x", ZIP_DEFLATED) as archive:
        for name, data in (
            (RULES, rules_path.read_bytes()),
            model_data,
            *templates,
        ):
            archive.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)


def _training_rows(corpus):
    rows = []
    for index, line in enumerate(corpus.splitlines(), 1):
        try:
            row = json.loads(line.decode("utf-8-sig"))
            if (not isinstance(row, dict) or not isinstance(row.get("text"), str)
                    or not row["text"].strip() or not isinstance(row.get("intents"), list)
                    or any(not isinstance(label, str) or not re.fullmatch(r"[a-z][a-z0-9_]*", label)
                           for label in row["intents"])
                    or any(not isinstance(row.get(field, ""), str)
                           for field in ("previous_user", "previous_assistant"))):
                raise ValueError("expected text, intent identifiers and optional context strings")
        except ValueError as exc:
            raise ValueError(f"{CORPUS}:{index}: {exc}") from exc
        rows.append(row)
    if not rows:
        raise ValueError("empty language pack training corpus")
    return rows


def _validate_style(style, language, gender):
    validate_style_version(style)
    if primary_language(style.get("language")) != language:
        raise ValueError("language pack, style, and requested language must agree")
    if style.get("speakerGender", "female") != gender:
        raise ValueError(f"voice template does not match agent_gender={gender}")


def _read_pack(pack, gender, *, require_ready):
    rules_data = (pack / RULES).read_text(encoding="utf-8")
    rules = LanguageRules.from_json(rules_data)
    template = pack / STYLE_TEMPLATES[gender]
    legacy_style = pack / STYLE
    if not template.is_file() and gender == "female" and legacy_style.is_file():
        template = legacy_style
    style = json.loads(template.read_text(encoding="utf-8"))
    _validate_style(style, rules.language, gender)
    if (pack / READY_WEIGHTS).is_file():
        return rules, rules_data, style, READY_WEIGHTS, (pack / READY_WEIGHTS).read_bytes()
    if require_ready:
        raise ValueError("the voice language pack must contain pretrained weights")
    return rules, rules_data, style, CORPUS, (pack / CORPUS).read_bytes()


def load_language_pack(pack, cache, *, language, gender="female"):
    model, style, _, _ = prepare_language_pack(pack, cache, language=language, gender=gender)
    return model, style


def prepare_language_pack(pack, cache, *, language, gender, require_ready=False):
    if gender not in STYLE_TEMPLATES:
        raise ValueError("agent_gender must be female or male")
    if pack.is_dir():
        rules, rules_data, style, model_file, data = _read_pack(pack, gender, require_ready=require_ready)
    else:
        try:
            with ZipFile(pack) as archive:
                common = (RULES, CORPUS)
                if sorted(archive.namelist()) not in (
                    sorted((*common, STYLE)),
                    sorted((*common, *STYLE_TEMPLATES.values())),
                    sorted((RULES, READY_WEIGHTS, *STYLE_TEMPLATES.values())),
                ):
                    raise ValueError("unexpected set of language pack files")
                if sum(member.file_size for member in archive.infolist()) > 4 * 1024 * 1024:
                    raise ValueError("language pack exceeds decoded size limit")
                rules, rules_data, style, model_file, data = _read_pack(ZipPath(archive), gender, require_ready=require_ready)
        except BadZipFile as exc:
            raise ValueError("invalid language pack ZIP") from exc
    if rules.language != primary_language(language):
        raise ValueError("language pack and requested language must agree")
    cache.mkdir(parents=True, exist_ok=True)
    if model_file == READY_WEIGHTS:
        key = hashlib.sha256(data).hexdigest()
        weights = cache / f"{rules.language}-{key}.json.gz"
        if weights.is_file() and hashlib.sha256(weights.read_bytes()).hexdigest() == key:
            classifier = load_weights(weights, rules=rules, expected_language=rules.language, require_rules_digest=True)
        else:
            with tempfile.TemporaryDirectory(dir=cache) as temporary:
                staged = Path(temporary) / weights.name
                staged.write_bytes(data)
                classifier = load_weights(staged, rules=rules, expected_language=rules.language, require_rules_digest=True)
                staged.replace(weights)
        return classifier, style, rules_data, weights

    corpus_digest = hashlib.sha256(data).hexdigest()
    key = hashlib.sha256(
        f"{TRAINING_VERSION}:{WEIGHTS_FORMAT}:{MODEL}:{rules.digest}:{corpus_digest}".encode("ascii")
    ).hexdigest()
    weights = cache / f"{rules.language}-{key}.json.gz"
    try:
        classifier = load_weights(weights, rules=rules, expected_language=rules.language)
    except (OSError, EOFError, ValueError):
        # A missing or unreadable cache can always be rebuilt from the package.
        rows = _training_rows(data)
        classifier = CLASSIFIERS[MODEL](rows, rules=rules)
        with tempfile.TemporaryDirectory(dir=cache) as temporary:
            staged = Path(temporary) / weights.name
            export_weights(staged, classifier, MODEL, len(rows), language=rules.language)
            staged.replace(weights)
    return classifier, style, rules_data, weights


def read_agent_gender(database):
    uri = database.resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        row = db.execute("SELECT value FROM alamp_meta WHERE key = 'agent_gender'").fetchone()
    if row is None or row[0] not in STYLE_TEMPLATES:
        raise ValueError("set the agent's grammatical gender before installing a voice template")
    return row[0]


def install_style(workspace, style, *, replace=False):
    target = workspace / STYLE
    validate_style_version(style)
    data = json.dumps({"schemaVersion": MYSTYLE_SCHEMA_VERSION, **style}, ensure_ascii=False, indent=2) + "\n"
    if target.exists() and target.read_text(encoding="utf-8") == data:
        return target
    with tempfile.TemporaryDirectory(dir=workspace) as temporary:
        staged = Path(temporary) / STYLE
        staged.write_text(data, encoding="utf-8")
        if replace:
            staged.replace(target)
        else:
            try:
                try:
                    target.hardlink_to(staged)
                except OSError as exc:
                    if exc.errno not in {errno.EACCES, errno.EPERM, errno.ENOTSUP}:
                        raise
                    # Android app storage may disallow hard links. Exclusive creation
                    # still prevents overwriting an agent's own bank.
                    with target.open("xb") as file:
                        try:
                            file.write(staged.read_bytes())
                            file.flush()
                        except BaseException:
                            target.unlink(missing_ok=True)
                            raise
            except FileExistsError as exc:
                raise ValueError(f"{target} already exists; use --replace-style to replace it") from exc
    return target


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--style", "--female-style", type=Path, default=TEMPLATE_DIR / STYLE_TEMPLATES["female"])
    parser.add_argument("--male-style", type=Path, default=TEMPLATE_DIR / STYLE_TEMPLATES["male"])
    parser.add_argument("--public", action="store_true", help="Use the public subset of the corpus and templates")
    parser.add_argument("--ready", action="store_true", help="Include pretrained weights instead of the corpus")
    args = parser.parse_args()
    build_russian_pack(args.output, args.style, args.male_style, public=args.public, ready=args.ready)


if __name__ == "__main__":
    main()
