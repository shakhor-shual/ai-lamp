"""Desktop experiment for Lana's Russian voice introductions (standard library only)."""
import argparse
from collections import defaultdict, deque
from functools import lru_cache
import gzip
import hashlib
import json
import math
from pathlib import Path
import random
import re

HERE = Path(__file__).resolve().parent
MYSTYLE_SCHEMA_VERSION = 1
INTENT_LABELS = (
    "question", "opinion", "interpersonal_reflection", "idea", "request_search",
    "recall_conversation", "correction", "emotion", "personal", "formal",
    "new_topic", "disclosure", "seek_support", "seek_listening", "playful",
    "flirt", "repair", "set_boundary", "work",
)


class LanguageRules:
    def __init__(self, path):
        self._load(json.loads(path.read_text(encoding="utf-8")))

    @classmethod
    def from_json(cls, raw):
        rules = cls.__new__(cls)
        rules._load(json.loads(raw))
        return rules

    def _load(self, data):
        self.language = primary_language(data["language"])
        self.runtime_profile = data["runtimeProfile"]
        if data["schemaVersion"] != 1 or LANGUAGE_PROFILES.get(self.language) != self.runtime_profile:
            raise ValueError("unsupported reaction rules profile")
        self.intents = {k: re.compile(v, re.I) for k, v in data["intentCues"].items()}
        self.context = {k: re.compile(v, re.I) for k, v in data["contextSignals"].items()}
        self.activities = {k: re.compile(v, re.I) for k, v in data["activitySignals"].items()}
        self.patterns = {k: re.compile(v, re.I) for k, v in data["patterns"].items()}
        self.forms = {k: frozenset(v) for k, v in data["turnForms"].items()}
        self.normalization = str.maketrans(data["normalization"])
        self.markers = data["continuationMarkers"]
        self.digest = hashlib.sha256(json.dumps(data, sort_keys=True, ensure_ascii=False,
                                                separators=(",", ":")).encode("utf-8")).hexdigest()

    def format_intro(self, phrase, gender="female"):
        return self.markers[gender].replace("{phrase}", phrase)


@lru_cache(maxsize=1)
def default_rules():
    import voice_language_data

    return LanguageRules(Path(voice_language_data.__file__).with_name("ru-rules.json"))


def seed_examples():
    return json.loads((HERE / "voice_language_data" / "seed.ru.json").read_text(encoding="utf-8"))


def __getattr__(name):
    # The existing desktop evaluation scripts import this training fixture.
    if name == "SEED":
        return seed_examples()
    raise AttributeError(name)

def unquoted_text(text, rules):
    return rules.patterns["quotation"].sub("", text)


def explicit_boundary(text, rules=None):
    rules = rules or default_rules()
    return any(rules.patterns["direct_boundary"].search(clause)
               and not rules.patterns["disavows_request"].match(clause)
               for clause in re.split(r"(?<=[.!?])\s+", unquoted_text(text, rules)))


def tokens(text, rules=None):
    rules = rules or default_rules()
    return re.findall(r"[^\W_]+", text.lower().translate(rules.normalization))


def features(text, previous_user="", previous_assistant="", rules=None):
    rules = rules or default_rules()
    words = tokens(text, rules)[:256]
    result = set(words)
    result.update("w:" + left + " " + right for left, right in zip(words, words[1:]))
    for word in words:
        marked = "^" + word + "$"
        result.update("c:" + marked[i:i + 3] for i in range(len(marked) - 2))
    if "?" in text:
        result.add("@question_mark")
    for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
        if set(words) & {word for word in tokens(previous, rules) if len(word) >= 5}:
            result.add("@" + role + "_overlap")
    if previous_user or previous_assistant:
        lead = " ".join(words[:2])
        result.add("@context_lead:" + lead)
        # Separate context vocabulary from the current speaker's words.
        for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
            context_words = tokens(previous, rules)[-80:]
            result.update(f"@ctx_{role}:{word}" for word in context_words if len(word) >= 4)
        for label in ("disclosure", "seek_support", "seek_listening", "playful", "repair", "set_boundary", "work"):
            for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
                matched_cue = (explicit_boundary(previous, rules) if label == "set_boundary"
                               else rules.intents[label].search(previous))
                if matched_cue:
                    result.add(f"@previous_{role}:{label}")
                    result.add(f"@after_{role}_{label}:{lead}")
    if previous_assistant.rstrip().endswith("?"):
        result.add("@after_question")
    return sorted(result)


def contextual_features(text, previous_user="", previous_assistant="", rules=None):
    rules = rules or default_rules()
    result = set(features(text, previous_user, previous_assistant, rules))
    if not (previous_user or previous_assistant):
        return sorted(result)
    current = tokens(text, rules)[:256]
    forms = set()
    if "?" in text:
        forms.add("question")
    if len(current) <= 6:
        forms.add("brief")
    if current and current[0] in rules.forms["acknowledgment"]:
        forms.add("acknowledgment")
    for kind in ("evaluative", "request"):
        if rules.forms[kind].intersection(current):
            forms.add(kind)
    signals = {
        role: {name for name, pattern in rules.context.items() if pattern.search(previous[-3000:])}
        for role, previous in (("user", previous_user), ("assistant", previous_assistant))
    }
    for role, names in signals.items():
        for name in names:
            result.add(f"@joint:{role}:{name}")
            result.update(f"@joint:{role}:{name}:{form}" for form in forms)
    for name in signals["user"] & signals["assistant"]:
        result.add(f"@joint:both:{name}")
        result.update(f"@joint:both:{name}:{form}" for form in forms)
    return sorted(result)


def sigmoid(value):
    return 1 / (1 + math.exp(-max(-40, min(40, value))))


class Classifier:
    feature_map = staticmethod(features)

    def __init__(self, examples, *, rules=None):
        self.rules = rules or default_rules()
        rows = [(self.feature_map(row["text"], row.get("previous_user", ""),
                          row.get("previous_assistant", ""), self.rules), set(row["intents"])) for row in examples]
        self.labels = sorted(set(INTENT_LABELS).union(*(labels for _, labels in rows)))
        self.weights = {label: defaultdict(float) for label in self.labels}
        self.bias = dict.fromkeys(self.labels, -2.0)
        rng = random.Random(17)
        for _ in range(24):
            rng.shuffle(rows)
            for keys, labels in rows:
                scale = math.sqrt(max(1, len(keys)))
                for label in self.labels:
                    weights = self.weights[label]
                    probability = sigmoid(self.bias[label] + sum(weights.get(k, 0) for k in keys) / scale)
                    delta = 0.18 * ((label in labels) - probability)
                    self.bias[label] += delta
                    for key in keys:
                        weights[key] += delta / scale

    def predict(self, text, previous_user, previous_assistant):
        keys = self.feature_map(text, previous_user, previous_assistant, self.rules)
        scale = math.sqrt(max(1, len(keys)))
        return {label: sigmoid(self.bias[label] + sum(weights.get(k, 0) for k in keys) / scale)
                for label, weights in self.weights.items()}


class ContextClassifier(Classifier):
    """Same learner with explicit features across speakers and turns."""

    feature_map = staticmethod(contextual_features)


class ContrastClassifier(ContextClassifier):
    """Learn which of two contexts licenses an intent for the same wording."""

    def __init__(self, examples, *, rules=None):
        super().__init__(examples, rules=rules)
        groups = defaultdict(list)
        for row in examples:
            if row.get("scene"):
                groups[row["scene"], tuple(tokens(row["text"], self.rules))].append(row)
        comparisons = []
        for rows in groups.values():
            if len(rows) != 2:
                continue
            left, right = rows
            lhs = set(self.feature_map(left["text"], left.get("previous_user", ""),
                                       left.get("previous_assistant", ""), self.rules))
            rhs = set(self.feature_map(right["text"], right.get("previous_user", ""),
                                       right.get("previous_assistant", ""), self.rules))
            # Common features cancel, so the update only rewards context.
            differences = [(key, 1) for key in sorted(lhs - rhs)]
            differences.extend((key, -1) for key in sorted(rhs - lhs))
            if not differences:
                continue
            first, second = set(left["intents"]), set(right["intents"])
            directions = [(label, 1) for label in sorted(first - second)]
            directions.extend((label, -1) for label in sorted(second - first))
            if directions:
                comparisons.append((differences, directions))

        rng = random.Random(23)
        for _ in range(16):
            rng.shuffle(comparisons)
            for differences, directions in comparisons:
                scale = math.sqrt(len(differences))
                for label, direction in directions:
                    weights = self.weights[label]
                    gap = sum(weights.get(key, 0) * sign for key, sign in differences) / scale
                    delta = 0.12 * direction * (1 - sigmoid(direction * gap))
                    for key, sign in differences:
                        weights[key] += delta * sign / scale


class SubjectClassifier(ContextClassifier):
    """Use the context classifier together with turn-level subject memory."""

    subject_memory = True


CLASSIFIERS = {"baseline": Classifier, "context": ContextClassifier,
               "contrast": ContrastClassifier, "subject": SubjectClassifier}


def load_jsonl(path):
    with path.open(encoding="utf-8-sig") as file:
        for line_num, line in enumerate(file, 1):
            if line.strip():
                try:
                    row = json.loads(line)
                    if isinstance(row, dict):
                        yield row
                    else:
                        raise ValueError("expected a JSON object")
                except ValueError as exc:
                    raise ValueError(f"{path}:{line_num}: {exc}") from exc


class ConversationState:
    """Short-lived state for one session, updated only from observed user turns."""

    TEMPORARY_MODES = frozenset({"personal", "support", "listening", "repair", "playful", "flirt"})
    TONE_LIMIT = 4  # Two unconfirmed substantive turns, or four acknowledgments.

    def __init__(self, *, decay_tone=True):
        self.mode = "open"
        self.distance = 1.0
        self.formality = 1.0
        self.boundary = False
        self.decay_tone = decay_tone
        self.unconfirmed_tone = 0

    def snapshot(self):
        return {
            "mode": self.mode, "distance": round(self.distance, 2),
            "formality": round(self.formality, 2), "boundary": self.boundary,
            "unconfirmedTone": self.unconfirmed_tone,
        }

    def update(self, scores, relation, *, ordinary_decline=False, brief_ack=False):
        if not self.decay_tone:
            return self._update_mode(scores, relation, ordinary_decline=ordinary_decline)

        before = self.mode
        # A bare acknowledgment sustains the thread briefly. Classifying it as
        # personal must not give an old social state a fresh lifetime.
        if brief_ack and before in self.TEMPORARY_MODES and scores["set_boundary"] < 0.55:
            signal = "carry"
        elif relation == "new_topic" and before in self.TEMPORARY_MODES and (
            scores["set_boundary"] < 0.55 and max(scores["work"], scores["formal"]) < 0.55
        ):
            self.mode = "open"
            signal = "new_topic"
        else:
            signal = self._update_mode(scores, relation, ordinary_decline=ordinary_decline)

        if self.mode not in self.TEMPORARY_MODES:
            self.unconfirmed_tone = 0
            if before in self.TEMPORARY_MODES and signal in {"new_topic", "work"}:
                self.distance = min(self.distance, 1.0)
                if signal == "new_topic":
                    self.formality = 1.0
                else:
                    self.formality = max(self.formality, 1.0)
        elif self.mode != before or signal not in {"carry", "activity_declined", "boundary_held"}:
            self.unconfirmed_tone = 0
        else:
            self.unconfirmed_tone += 1 if brief_ack else 2
            if self.unconfirmed_tone >= self.TONE_LIMIT:
                self.mode = "space" if self.boundary else "open"
                self.distance = min(self.distance, 0.8 if self.boundary else 1.0)
                self.formality = 1.0
                return "tone_expired"
        return signal

    def _update_mode(self, scores, relation, *, ordinary_decline=False):
        if ordinary_decline:
            return "activity_declined"
        if scores["set_boundary"] >= 0.55:
            self.boundary = True
            self.mode = "space"
            self.distance = min(self.distance, 0.8)
            return "set_boundary"
        if scores["work"] >= 0.55 or scores["formal"] >= 0.55:
            self.mode = "work"
            if scores["formal"] >= 0.55:
                self.formality = min(3, self.formality + 0.8)
            return "work"
        if self.boundary and max(scores.get("prefer_nonsexual_closeness", 0), scores["seek_support"]) >= 0.55:
            self.mode = "support"
            return "boundary_support"
        if scores["seek_listening"] >= 0.55:
            self.mode = "listening"
            self.distance = min(3, self.distance + 0.55)
            self.formality = max(0, self.formality - 0.35)
            return "seek_listening"
        if self.mode == "listening" and scores["opinion"] >= 0.55:
            self.mode = "personal"
            return "opinion"
        social_modes = {
            "disclosure": "personal", "seek_support": "support", "repair": "repair",
            "playful": "playful", "flirt": "flirt", "personal": "personal",
            "emotion": "personal",
        }
        signal = max(social_modes, key=scores.get)
        if scores[signal] >= 0.5:
            if self.boundary:
                return "boundary_held"
            self.mode = social_modes[signal]
            self.distance = min(3, self.distance + 0.55)
            self.formality = max(0, self.formality - 0.35)
            return signal
        if relation == "new_topic":
            self.mode = "open"
            return "new_topic"
        return "carry"


def subjects(text, rules):
    return {name for name, pattern in rules.activities.items() if pattern.search(text)}


class SubjectMemory:
    def __init__(self, rules):
        self.rules = rules
        self.current = None
        self.pending = None
        self.age = 0

    def observe(self, text, assistant, scores, boundary=False):
        rules = self.rules
        patterns = rules.patterns
        if assistant:
            offered = set()
            # Inspect each proposed action separately to detect competing referents.
            for clause in patterns["offer_split"].split(assistant):
                if patterns["offer"].search(clause):
                    offered.update(subjects(clause, rules))
            if patterns["offer"].search(assistant):
                offered.update(subjects(assistant, rules))
                self.pending = next(iter(offered)) if len(offered) == 1 else None
                if len(offered) > 1:
                    self.current = None
            if self.pending:
                self.age = 0

        explicit = subjects(text, rules)
        uncertain = patterns["uncertain"].search(text)
        short = len(tokens(text, rules)) <= 12
        subject = next(iter(explicit)) if len(explicit) == 1 else None
        if not explicit and short and not uncertain and (patterns["affirm"].search(text) or patterns["decline"].search(text)
                                      or patterns["pause"].search(text) or patterns["continue"].search(text)):
            subject = self.pending or (self.current if self.age <= 1 else None)
        action = "unknown"
        # Quoted refusals and discussion of what was said are not requests.
        spoken = unquoted_text(text, rules)
        disavows_request = patterns["disavows_request"].match(spoken)
        if subject:
            self.current = subject
            self.age = 0
            if patterns["decline"].search(spoken) and not disavows_request:
                action = "decline"
            elif patterns["pause"].search(text):
                action = "pause"
            elif patterns["slow"].search(text):
                action = "slow"
            elif not uncertain and (patterns["affirm"].search(text) or patterns["continue"].search(text)):
                action = "continue"
            if action != "unknown":
                self.pending = None
        else:
            self.age += 1
            if self.age > 1 or len(explicit) > 1 or scores.get("new_topic", 0) >= 0.55:
                self.current = self.pending = None

        # Transfer narrowly supported readings into the existing intent channel.
        if subject == "intimacy":
            if action == "decline":
                scores["set_boundary"] = max(scores.get("set_boundary", 0), 0.85)
            elif action == "slow":
                scores["slow_intimacy"] = max(scores.get("slow_intimacy", 0), 0.85)
            if action in {"continue", "slow"} and patterns["affirm"].search(text) and not boundary:
                scores["continue_intimacy"] = max(scores.get("continue_intimacy", 0), 0.85)
        return {"subject": subject, "action": action, "current": self.current, "pending": self.pending}


def work_transition(text, understood, rules):
    patterns = rules.patterns
    spoken = unquoted_text(text, rules).strip()
    if explicit_boundary(spoken, rules) or patterns["decline"].search(spoken):
        return None
    if patterns["work_switch"].search(spoken) and (
            "work" in subjects(spoken, rules)
            or patterns["work_subject"].search(spoken)):
        return "explicit"
    if (understood and understood["subject"] == "work"
            and understood["action"] in {"continue", "slow"} and patterns["work_continuation"].search(spoken)):
        return "slower" if understood["action"] == "slow" else "continuation"
    return None


def validate_style_version(style):
    if not isinstance(style, dict):
        raise ValueError("MyStyle must be a JSON object")
    # Existing banks predate the version field but already use this schema.
    version = style.get("schemaVersion", 1)
    if type(version) is not int or version != MYSTYLE_SCHEMA_VERSION:
        raise ValueError(f"unsupported MyStyle schema version: {version!r}")


class ReactionEngine:
    def __init__(self, classifier, style, rng, *, decay_tone=True, recognize_work=True):
        validate_style_version(style)
        self.classifier = classifier
        self.rules = getattr(classifier, "rules", None) or default_rules()
        self.speaker_gender = style.get("speakerGender", "female")
        if self.speaker_gender not in self.rules.markers:
            raise ValueError("unknown voice bank speakerGender")
        self.rng = rng
        self.style = style
        self.phrases = [phrase for group in style["phrases"].values() for phrase in group]
        self.recent = deque(maxlen=6)
        self.state = ConversationState(decay_tone=decay_tone)
        self.recognize_work = recognize_work
        self.subject_memory = SubjectMemory(self.rules) if getattr(classifier, "subject_memory", False) else None

    def _repeat_group(self, phrase):
        return phrase.get("ranking", {}).get("repeatGroup") or " ".join(tokens(phrase["text"], self.rules)[:3])

    def remember_introduction(self, text):
        phrase = next((p for p in self.phrases if p["text"] == text), {"text": text})
        self.recent.append(self._repeat_group(phrase))

    def react(self, text, previous_user="", previous_assistant="", ready_in=None, *, remember=True):
        scores = self.classifier.predict(text, previous_user, previous_assistant)
        raw_boundary_score = scores.get("set_boundary", 0)
        direct_boundary = explicit_boundary(text, self.rules)
        if direct_boundary:
            scores["set_boundary"] = max(raw_boundary_score, 0.85)
        for label, cue in self.rules.intents.items():
            observed = unquoted_text(text, self.rules) if label == "work" else text
            if cue.search(observed):
                scores[label] = max(scores.get(label, 0), 0.65)
        if "?" in text:
            scores["question"] = max(scores["question"], 0.53)
        relation = "unknown"
        if scores["new_topic"] >= 0.45:
            relation = "new_topic"
        elif scores["correction"] >= 0.45 and previous_assistant:
            relation = "correction"
        elif previous_assistant.rstrip().endswith("?") and len(tokens(text, self.rules)) <= 6:
            relation = "answer"
        elif previous_assistant and (
            self.rules.patterns["turn_continuation"].match(text)
            or "@user_overlap" in features(text, previous_user, previous_assistant, self.rules)
        ):
            relation = "continuation"

        understood = (self.subject_memory.observe(text, previous_assistant, scores, self.state.boundary)
                      if self.subject_memory else None)
        raw_work_score = scores.get("work", 0)
        work_signal = work_transition(text, understood, self.rules) if self.recognize_work else None
        if work_signal and scores["set_boundary"] < 0.55:
            scores["work"] = max(raw_work_score, 0.82)
        ordinary_decline = bool(understood and understood["action"] == "decline"
                                and understood["subject"] in {"reading", "work"} and not direct_boundary)
        brief_ack = bool(self.rules.patterns["brief_ack"].fullmatch(text))
        before = self.state.snapshot()
        signal = self.state.update(scores, relation, ordinary_decline=ordinary_decline, brief_ack=brief_ack)
        after = self.state.snapshot()
        delta = after["distance"] - before["distance"]
        shift = "closer" if delta > 0 else "cooler" if delta < 0 else "steady"

        boundary_acknowledged = (
            self.state.boundary and signal in {"boundary_held", "carry", "tone_expired"}
            and self.rules.patterns["boundary_ack"].fullmatch(text)
        )
        candidates = []
        fallback = []
        for phrase in self.phrases:
            profile = phrase.get("ranking", {})
            if any(scores.get(label, 0) < 0.55 for label in profile.get("requires", [])):
                continue
            if any(scores.get(label, 0) >= 0.55 for label in profile.get("avoidIntents", [])):
                continue
            if profile.get("turnRelations") and relation not in profile["turnRelations"]:
                continue
            if profile.get("distanceShift") and shift not in profile["distanceShift"]:
                continue
            seconds = phrase["estimatedSeconds"]
            if profile.get("handoff") == "immediate" and (ready_in is None or ready_in > seconds):
                continue
            if profile.get("workTransition") and (
                profile["workTransition"] != work_signal or signal != "work"
            ):
                continue
            if profile.get("boundaryAcknowledgment") and not boundary_acknowledged:
                continue
            if profile.get("boundarySupport") and signal != "boundary_support":
                continue
            if (self.state.boundary and not profile.get("boundarySupport")
                    and (phrase.get("tone") in {"warm", "surprised"} or profile.get("socialModes"))):
                continue
            if profile.get("subjectAction"):
                if not understood or profile["subjectAction"] != [understood["subject"], understood["action"]]:
                    continue
                if self.state.boundary and understood["action"] != "decline":
                    continue
            if profile.get("fallback"):
                fallback.append(phrase)
            intents = profile.get("intents", profile.get("requires", []))
            if (profile.get("boundaryAcknowledgment") or profile.get("subjectAction")
                    or self.state.mode in profile.get("socialModes", [])
                    or (intents and max(scores.get(label, 0) for label in intents) >= 0.45)):
                candidates.append(phrase)
        pool = candidates or fallback
        if not pool:
            raise ValueError("style has no eligible fallback introduction")

        def rank(phrase):
            profile = phrase.get("ranking", {})
            value = max((scores.get(i, 0) for i in profile.get("intents", profile.get("requires", []))),
                        default=0.0)
            if self.state.mode in profile.get("socialModes", []):
                value += 0.5
            if profile.get("boundarySupport") or profile.get("boundaryAcknowledgment"):
                value += 0.55
            if profile.get("workTransition"):
                value += 0.55
            if understood and profile.get("subjectAction"):
                value += 0.8
            if ("interpersonal_reflection" in profile.get("requires", [])
                    and self.state.mode not in {"listening", "support", "space"}):
                value += 0.35
            for key, current in (("distance", after["distance"]), ("formality", after["formality"])):
                low, high = profile.get(key, (0, 3))
                value -= 0.35 * max(low - current, current - high, 0)
            if ready_in is not None:
                value -= 0.03 * abs(phrase["estimatedSeconds"] - ready_in)
            return value

        ranked = sorted(((rank(p), p) for p in pool), key=lambda item: item[0], reverse=True)
        shortlist = [(score, p) for score, p in ranked if score >= ranked[0][0] - 0.25]
        weights = [math.exp(4 * score) / (1 + 4 * self.recent.count(self._repeat_group(p)))
                   for score, p in shortlist]
        _, chosen = self.rng.choices(shortlist, weights=weights, k=1)[0]
        if remember:
            self.recent.append(self._repeat_group(chosen))
        return {
            "text": text, "intents": {k: round(v, 3) for k, v in scores.items()},
            "relation": relation, "distance": after["distance"],
            "formality": after["formality"], "distanceShift": shift,
            "stateBefore": before, "stateSignal": signal, "stateAfter": after,
            "boundaryEvidence": {"classifierScore": round(raw_boundary_score, 3),
                                 "directRequest": direct_boundary, "ordinaryDecline": ordinary_decline},
            "subjectMemory": understood,
            "workEvidence": {"classifierScore": round(raw_work_score, 3), "transition": work_signal},
            "fallback": not candidates, "introduction": chosen["text"],
            "estimatedSeconds": chosen["estimatedSeconds"],
            "candidates": [p["text"] for _, p in shortlist],
            "annotated": text + "\n\n" + self.rules.format_intro(chosen["text"], self.speaker_gender),
        }


# Increment the format when feature extraction or model encoding changes.
WEIGHTS_FORMAT = "lamp-reaction-weights-v2"
LEGACY_WEIGHTS_FORMAT = "lamp-reaction-weights-v1"
DEFAULT_LANGUAGE = "ru"
LANGUAGE_PROFILES = {"ru": "ru-reactive-v1"}
SUPPORTED_LANGUAGES = frozenset(LANGUAGE_PROFILES)


def primary_language(tag):
    if not isinstance(tag, str) or not re.fullmatch(r"[a-zA-Z]{2,3}(?:[-_][a-zA-Z0-9]{2,8})*", tag):
        raise ValueError(f"invalid language tag: {tag!r}")
    return tag.replace("_", "-").split("-")[0].lower()


def export_weights(path, classifier, model, training_rows, *, language=DEFAULT_LANGUAGE):
    language = primary_language(language)
    if language not in SUPPORTED_LANGUAGES:
        raise ValueError(f"unsupported analysis language: {language}")
    payload = {
        "format": WEIGHTS_FORMAT, "language": language, "model": model,
        "trainingRows": training_rows, "rulesSha256": classifier.rules.digest,
        "bias": classifier.bias, "weights": classifier.weights,
    }
    encoded = json.dumps(payload, ensure_ascii=False, allow_nan=False,
                         separators=(",", ":"), sort_keys=True).encode("utf-8")
    compressed = gzip.compress(encoded, mtime=0)
    with path.open("xb") as file:
        file.write(compressed)


def load_weights(path, *, expected_language=DEFAULT_LANGUAGE, rules=None, require_rules_digest=False):
    expected_language = primary_language(expected_language)
    limit = 32 * 1024 * 1024
    with gzip.open(path, "rb") as file:
        raw = file.read(limit + 1)
    if len(raw) > limit:
        raise ValueError("reaction weights exceed decoded size limit")
    payload = json.loads(raw)
    if not isinstance(payload, dict) or payload.get("format") not in {WEIGHTS_FORMAT, LEGACY_WEIGHTS_FORMAT}:
        raise ValueError("unsupported reaction weights format")
    # Version 1 was shipped only for Russian and has no language field.
    language = (DEFAULT_LANGUAGE if payload["format"] == LEGACY_WEIGHTS_FORMAT
                else primary_language(payload.get("language")))
    if language != expected_language:
        raise ValueError(f"weights are for {language}, requested language is {expected_language}")
    if language not in SUPPORTED_LANGUAGES:
        raise ValueError(f"unsupported analysis language: {language}")
    rules = rules or default_rules()
    fallback_digest = None if require_rules_digest else rules.digest
    if rules.language != language or payload.get("rulesSha256", fallback_digest) != rules.digest:
        raise ValueError("reaction weights and language rules do not match")
    model = payload.get("model")
    if not isinstance(model, str) or model not in CLASSIFIERS:
        raise ValueError("unknown classifier in reaction weights")
    bias, weights = payload.get("bias"), payload.get("weights")
    if not isinstance(bias, dict) or not isinstance(weights, dict):
        raise ValueError("reaction weights must contain bias and weights objects")
    if bias.keys() != weights.keys() or not set(INTENT_LABELS).issubset(bias):
        raise ValueError("classifier labels and weight tables do not match")

    def finite_number(value):
        return type(value) in (float, int) and math.isfinite(value)

    if not all(finite_number(value) for value in bias.values()) or not all(
        isinstance(table, dict) and all(finite_number(value) for value in table.values())
        for table in weights.values()
    ):
        raise ValueError("classifier weights must be finite numbers")
    # Scoring only needs these fields. Bypass the training constructor.
    classifier = CLASSIFIERS[model].__new__(CLASSIFIERS[model])
    classifier.labels = sorted(bias)
    classifier.bias = bias
    classifier.weights = weights
    classifier.language = language
    classifier.rules = rules
    return classifier


def desktop_profile():
    return json.loads((HERE / "corpus" / "desktop-profile.json").read_text(encoding="utf-8"))


def desktop_training_paths(profile):
    return [HERE / "corpus" / filename for filename in profile["training"]]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--text")
    source.add_argument("--archive", type=Path, help="Session-ordered JSONL messages")
    source.add_argument("--export-weights", type=Path, help="Train and save compressed model weights")
    source.add_argument("--install-style", type=Path, metavar="WORKSPACE",
                        help="Install the selected pack template as the agent's MyStyle.json")
    parser.add_argument("--style", type=Path, help="Override the voice bank")
    parser.add_argument("--train", type=Path, action="append", default=[],
                        help="Additional labeled JSONL examples; repeat for multiple files")
    parser.add_argument("--previous-user", default="")
    parser.add_argument("--previous-assistant", default="")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--model", choices=CLASSIFIERS)
    parser.add_argument("--desktop", action="store_true", help="Train from the bundled desktop profile")
    model_source = parser.add_mutually_exclusive_group()
    model_source.add_argument("--load-weights", type=Path, help="Load ready weights without training")
    model_source.add_argument("--language-pack", type=Path, help="Language pack ZIP or unpacked directory")
    parser.add_argument("--agent-db", type=Path, help="Agent SQLite database with its grammatical gender")
    parser.add_argument("--replace-style", action="store_true", help="Replace an existing MyStyle.json when installing")
    parser.add_argument("--weights-cache", type=Path, default=Path.home() / ".cache" / "ailamp" / "voice")
    parser.add_argument("--language", default=DEFAULT_LANGUAGE, help="Language tag for training or saved weights")
    parser.add_argument("--legacy-tone", action="store_true", help="Keep the old indefinitely sticky tone")
    parser.add_argument("--limit", type=int)
    parser.add_argument("--ready-in", type=float, help="Seconds until the main reply is ready")
    args = parser.parse_args()
    if args.install_style and (not args.language_pack or not args.agent_db or args.style):
        parser.error("--install-style requires --language-pack and --agent-db and selects its own style")
    if args.agent_db and not args.language_pack:
        parser.error("--agent-db requires --language-pack")
    if args.replace_style and not args.install_style:
        parser.error("--replace-style requires --install-style")
    style = None
    if args.language_pack:
        if args.desktop or args.train or args.model or args.export_weights:
            parser.error("--language-pack cannot be combined with training options")
        import sqlite3
        from reaction_language_pack import install_style, load_language_pack, read_agent_gender

        try:
            gender = read_agent_gender(args.agent_db) if args.agent_db else "female"
            classifier, style = load_language_pack(args.language_pack, args.weights_cache,
                                                   language=args.language, gender=gender)
            if args.install_style:
                print(install_style(args.install_style, style, replace=args.replace_style))
                return
        except (OSError, ValueError, KeyError, TypeError, re.error, sqlite3.Error) as exc:
            parser.error(f"{args.language_pack}: {exc}")
    elif args.load_weights:
        if args.desktop or args.train or args.model or args.export_weights:
            parser.error("--load-weights cannot be combined with training options")
        try:
            classifier = load_weights(args.load_weights, expected_language=args.language)
        except (OSError, ValueError, EOFError) as exc:
            parser.error(f"{args.load_weights}: {exc}")
    else:
        try:
            language = primary_language(args.language)
        except ValueError as exc:
            parser.error(str(exc))
        if language not in SUPPORTED_LANGUAGES:
            parser.error(f"unsupported analysis language: {language}")
        examples = [{"text": text, "intents": [label]}
                    for label, texts in seed_examples().items() for text in texts]
        profile = desktop_profile() if args.desktop else None
        for path in (desktop_training_paths(profile) if profile else []) + args.train:
            examples.extend(load_jsonl(path))
        model = args.model or (profile["model"] if profile else "baseline")
        classifier = CLASSIFIERS[model](examples)
        if args.export_weights:
            try:
                export_weights(args.export_weights, classifier, model, len(examples), language=language)
            except OSError as exc:
                parser.error(f"{args.export_weights}: {exc}")
            return
    if args.style is not None or style is None:
        style = json.loads((args.style or HERE / "lana-prototype-style.json").read_text(encoding="utf-8"))
    rng = random.Random(args.seed)
    if args.text is not None:
        engine = ReactionEngine(classifier, style, rng, decay_tone=not args.legacy_tone)
        print(json.dumps(engine.react(args.text, args.previous_user, args.previous_assistant,
                                      args.ready_in), ensure_ascii=False, indent=2))
        return

    sessions = {}
    count = 0
    for row in load_jsonl(args.archive):
        role, text = row.get("role"), row.get("content", row.get("text"))
        if role not in {"user", "assistant"} or not isinstance(text, str) or not text.strip():
            continue
        session = row.get("session_key") or row.get("sessionID") or "default"
        if session not in sessions:
            sessions[session] = ReactionEngine(classifier, style, rng, decay_tone=not args.legacy_tone), "", ""
        engine, previous_user, previous_assistant = sessions[session]
        if role == "assistant":
            sessions[session] = engine, previous_user, text
            continue
        result = engine.react(text, previous_user, previous_assistant, args.ready_in)
        print(json.dumps({"session_key": session, **result}, ensure_ascii=False))
        sessions[session] = engine, text, ""
        count += 1
        if args.limit is not None and count >= args.limit:
            break


if __name__ == "__main__":
    main()
