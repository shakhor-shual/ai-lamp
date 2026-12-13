"""Desktop experiment for Lana's Russian voice introductions (standard library only)."""
import argparse
from collections import defaultdict, deque
import gzip
import json
import math
from pathlib import Path
import random
import re

HERE = Path(__file__).resolve().parent
SEED = {
    "question": ["почему так происходит", "как это будет работать", "а это вообще возможно",
                 "что это значит", "сколько это занимает", "когда это случилось"],
    "opinion": ["что ты об этом думаешь", "как тебе эта идея", "как по твоему лучше",
                "мне интересно твоё мнение", "ты как считаешь", "что бы ты выбрала"],
    "interpersonal_reflection": ["я слишком резко ответил", "как думаешь, я её обидел",
                                 "я не перегнул палку в разговоре", "я был с ним груб",
                                 "а вдруг мои слова её задели"],
    "idea": ["у меня появилась идея", "а что если попробовать иначе", "меня тут осенило",
             "давай попробуем сделать проще", "может быть сделаем наоборот", "слушай я придумал"],
    "request_search": ["поищи в интернете", "найди в сети сколько это стоит", "погугли пожалуйста",
                       "найди свежую информацию", "посмотри цены в интернете", "проверь по источникам"],
    "recall_conversation": ["помнишь о чём мы говорили", "вспомни наш прошлый разговор",
                            "что мы обсуждали вчера", "давай вернёмся к тому разговору",
                            "ты помнишь что я тебе рассказывал", "напомни о чём мы тогда договорились"],
    "correction": ["нет я не про это", "ты меня не так поняла", "я имел в виду другое",
                   "нет всё наоборот", "я не это сказал", "немного поправлю"],
    "emotion": ["мне сейчас грустно", "я сегодня совсем вымотался", "мне очень тревожно",
                "я так рад что ты рядом", "мне хочется поделиться как я себя чувствую"],
    "personal": ["мне тепло с тобой", "мне хочется побыть с тобой", "ты мне очень дорога",
                 "я скучал по тебе", "мне хочется поделиться с тобой чем-то личным"],
    "formal": ["прошу предоставить отчёт", "добрый день уточните пожалуйста",
               "ответьте по существу", "перейдём к рабочему вопросу", "прошу сообщить результат"],
    "new_topic": ["кстати совсем другая тема", "ладно сменим тему", "теперь про другое",
                  "давай поговорим о другом", "перейдём к следующему вопросу"],
    "disclosure": ["мне трудно об этом говорить", "я никому об этом не рассказывал",
                   "мне одиноко в последнее время", "хочу поделиться с тобой чем-то личным"],
    "seek_support": ["побудь со мной", "можешь просто выслушать меня", "мне сейчас нужна поддержка",
                     "мне нужно чтобы кто-то был рядом"],
    "seek_listening": ["можешь просто выслушать меня", "мне надо выговориться",
                       "я хочу рассказать без советов", "послушай меня немного"],
    "playful": ["ну ты и хитрюга", "я же шучу", "попалась, вот это я тебя подловил",
                "так и знала что ты меня поддразниваешь"],
    "flirt": ["ты очаровательно улыбаешься", "ты меня опять смущаешь своей улыбкой",
              "я бы пригласил тебя на свидание", "ты так мило со мной флиртуешь"],
    "repair": ["прости я погорячился", "давай помиримся", "мне жаль что я тебя задел",
               "давай попробуем услышать друг друга"],
    "set_boundary": ["оставь меня пока в покое", "я пока не хочу об этом говорить",
                     "давай сейчас без нежностей", "пожалуйста перестань меня поддразнивать"],
    "work": ["вернёмся к работе", "покажи где лежит лог", "давай проверим сборку",
             "теперь посмотрим настройки приложения"],
}


# Explicit cues complement the small seed corpus. Scores remain uncalibrated.
CUES = {
    "opinion": r"\b(как думаешь|как ты думаешь|что думаешь|как считаешь|как ты считаешь|что ты об этом думаешь)\b",
    "interpersonal_reflection": r"\bя\s+(?:(?:не|слишком)\s+)?(?:резко ответил[а]?|грубо ответил[а]?|перегнул[а]? палку|(?:её|ее|его|тебя) обидел[а]?)\b",
    "idea": r"\b(а что если|у меня (тут )?идея|я (тут )?придумал[а]?|а давай)\b",
    "correction": r"^\s*(нет[, ]+я|я имел[а]? в виду|ты меня не так)\b",
    "new_topic": r"\b(сменим тему|теперь (давай )?(о|про) друг|перейд[её]м к друг)",
    "disclosure": r"\b(мне одиноко|мне трудно об этом говорить|никому об этом не рассказывал[а]?)\b",
    "seek_support": r"\b(побудь со мной|просто выслушай|мне нужна поддержка)\b",
    "prefer_nonsexual_closeness": r"\b(?:просто побудь рядом|просто останься рядом|просто держи меня за руку|давай просто обнимемся)\b",
    "seek_listening": r"\b(выговориться|просто выслушай|без советов|послушай меня немного)\b",
    "playful": r"\b(ну ты и хитрюга|я же шучу|я тебя подловил[а]?)\b",
    "repair": r"\b(давай помиримся|прости[, ]+я погорячился|мне жаль что я тебя задел)\b",

    "work": r"\b(верн[её]мся к работе|перейд[её]м к делу|покажи .*где лежит лог)\b",
}


# Direct requests to stop discussing a subject. Generic "no, let's stop"
# still needs the proposed activity to distinguish reading from intimacy.
DIRECT_BOUNDARY = re.compile(
    r"\b(?:давай (?:сейчас |пока )?без (?:нежностей|шуток)|"
    r"не хочу (?:пока )?об этом говорить|оставь меня (?:пока )?в покое|"
    r"не готов[а]? (?:(?:пока|дальше) )?(?:говорить об этом|это обсуждать)(?: дальше)?|"
    r"не хочу (?:дальше )?(?:это обсуждать|продолжать этот разговор))\b",
    re.IGNORECASE,
)
DISAVOWS_REQUEST = re.compile(
    r"^\s*(?:нет[, ]+)?я\s+не\s+(?:говорю|сказал[а]?|прошу)\b", re.IGNORECASE
)


def unquoted_text(text):
    return re.sub(r'«[^»]*»|"[^"]*"', "", text)


def explicit_boundary(text):
    return any(DIRECT_BOUNDARY.search(clause) and not DISAVOWS_REQUEST.match(clause)
               for clause in re.split(r"(?<=[.!?])\s+", unquoted_text(text)))


def tokens(text):
    return re.findall(r"[^\W_]+", text.lower().replace("ё", "е"))


def features(text, previous_user="", previous_assistant=""):
    words = tokens(text)[:256]
    result = set(words)
    result.update("w:" + left + " " + right for left, right in zip(words, words[1:]))
    for word in words:
        marked = "^" + word + "$"
        result.update("c:" + marked[i:i + 3] for i in range(len(marked) - 2))
    if "?" in text:
        result.add("@question_mark")
    for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
        if set(words) & {word for word in tokens(previous) if len(word) >= 5}:
            result.add("@" + role + "_overlap")
    if previous_user or previous_assistant:
        lead = " ".join(words[:2])
        result.add("@context_lead:" + lead)
        # Separate context vocabulary from the current speaker's words.
        for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
            context_words = tokens(previous)[-80:]
            result.update(f"@ctx_{role}:{word}" for word in context_words if len(word) >= 4)
        for label in ("disclosure", "seek_support", "seek_listening", "playful", "repair", "set_boundary", "work"):
            cue = DIRECT_BOUNDARY if label == "set_boundary" else CUES[label]
            for role, previous in (("user", previous_user), ("assistant", previous_assistant)):
                matched_cue = explicit_boundary(previous) if label == "set_boundary" else re.search(
                    cue, previous, re.IGNORECASE
                )
                if matched_cue:
                    result.add(f"@previous_{role}:{label}")
                    result.add(f"@after_{role}_{label}:{lead}")
    if previous_assistant.rstrip().endswith("?"):
        result.add("@after_question")
    return sorted(result)


# Topic and tone cues are role-specific and crossed with the form of the
# current turn. A short question after a conflict is thus a different feature
# from the same short question after a discussion of an artifact.
CONTEXT_SIGNALS = {
    "conflict": r"ссор|повздор|обиде|резко|накрич|задел|нагруб|несправедлив|перебил",
    "vulnerability": r"раним|тревож|одинок|страш|не(?:легко|приятно)|больно|выговор",
    "play": r"шут|дразн|подкол|хитрюг|рассмеш|ха.ха",
    "boundary": r"прекрат|перестан|без (?:шуток|нежност)|не хочу|неприятно|некомфортно",
    "work": r"сборк|проект|код|программ|график|таблиц|настройк|отч[её]т|рабоч|лог(?:и|ах)?\b",
    "advice": r"совет|решени|вариант|мнение|думаешь|считаешь|подскаж",
    "listening": r"выслуш|выговор|договор|побудь|послуш|я рядом",
    "relationship": r"друг|подруг|сестр|брат|соскуч|любл|нежн|тепло",
}
CONTEXT_PATTERNS = {name: re.compile(pattern, re.IGNORECASE)
                    for name, pattern in CONTEXT_SIGNALS.items()}


def contextual_features(text, previous_user="", previous_assistant=""):
    result = set(features(text, previous_user, previous_assistant))
    if not (previous_user or previous_assistant):
        return sorted(result)
    current = tokens(text)[:256]
    forms = set()
    if "?" in text:
        forms.add("question")
    if len(current) <= 6:
        forms.add("brief")
    if current and current[0] in {"угу", "да", "точно", "ладно", "понятно"}:
        forms.add("acknowledgment")
    if any(w in current for w in {"хватит", "перестань", "прекрати", "лишнее", "резко",
                                  "слишком", "переборщил", "перегнул"}):
        forms.add("evaluative")
    if any(w in current for w in {"пожалуйста", "давай", "можешь", "хочу", "надо"}):
        forms.add("request")
    signals = {
        role: {name for name, pattern in CONTEXT_PATTERNS.items() if pattern.search(previous[-3000:])}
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

    def __init__(self, examples):
        rows = [(self.feature_map(row["text"], row.get("previous_user", ""),
                          row.get("previous_assistant", "")), set(row["intents"])) for row in examples]
        self.labels = sorted(set(SEED).union(*(labels for _, labels in rows)))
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
        keys = self.feature_map(text, previous_user, previous_assistant)
        scale = math.sqrt(max(1, len(keys)))
        return {label: sigmoid(self.bias[label] + sum(weights.get(k, 0) for k in keys) / scale)
                for label, weights in self.weights.items()}


class ContextClassifier(Classifier):
    """Same learner with explicit features across speakers and turns."""

    feature_map = staticmethod(contextual_features)


class ContrastClassifier(ContextClassifier):
    """Learn which of two contexts licenses an intent for the same wording."""

    def __init__(self, examples):
        super().__init__(examples)
        groups = defaultdict(list)
        for row in examples:
            if row.get("scene"):
                groups[row["scene"], tuple(tokens(row["text"]))].append(row)
        comparisons = []
        for rows in groups.values():
            if len(rows) != 2:
                continue
            left, right = rows
            lhs = set(self.feature_map(left["text"], left.get("previous_user", ""),
                                       left.get("previous_assistant", "")))
            rhs = set(self.feature_map(right["text"], right.get("previous_user", ""),
                                       right.get("previous_assistant", "")))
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


ACTIVITY_NAMES = {
    "intimacy": re.compile(r"поцел|целова|целу(?:ю|ешь|ет)|близост", re.IGNORECASE),
    "reading": re.compile(r"\b(?:(?:про|до|пере)?чита\w*|глав[уы]|вслух)\b", re.IGNORECASE),
    "work": re.compile(r"код|лог[аи]?\b|сборк|проект|отч[её]т|файл|настройк", re.IGNORECASE),
}
WORK_SWITCH = re.compile(
    r"^(?:(?:хорошо|ладно|так|а теперь|теперь|ну|кстати)[, ]+)*"
    r"(?:рабочий вопрос\s*[:—-]|(?:верн[её]мся|перейд[её]м|возвращаемся) к (?:работе|делу)|"
    r"(?:давай(?:те)? +)?(?:теперь +)?(?:займ[её]мся|обсудим|разбер[её]м|проверим|"
    r"сверим|посмотрим|покажи(?:те)?|откроем|открой(?:те)?)\b)",
    re.IGNORECASE,
)
WORK_CONTINUATION = re.compile(
    r"^\s*(?:(?:да|угу|хорошо)[, .]+)?(?:давай(?:те)? дальше|продолжай(?:те)?|продолжим)\b",
    re.IGNORECASE,
)
OFFER = re.compile(r"\?|\b(?:давай|предлагаю|могу|хочешь|продолжим)\b", re.IGNORECASE)
DECLINE = re.compile(r"(?:^|[.!?]\s*)нет\b|\b(?:стоп|остановись|прекрати|не хочу|хватит)\b",
                     re.IGNORECASE)
AFFIRM = re.compile(r"^\s*(?:да|хочу|очень хочу|можно|давай|продолжай|ещ[её])(?:\b|$)",
                    re.IGNORECASE)
CONTINUE = re.compile(r"\b(?:продолжай|продолжим|ещ[её]|хочу|помедленнее|медленнее)\b",
                       re.IGNORECASE)
SLOW = re.compile(r"\b(?:помедленнее|медленнее|не спеша|не торопись)\b", re.IGNORECASE)
PAUSE = re.compile(r"\b(?:подожди|погоди|пауза)\b", re.IGNORECASE)


def subjects(text):
    return {name for name, pattern in ACTIVITY_NAMES.items() if pattern.search(text)}


class SubjectMemory:
    def __init__(self):
        self.current = None
        self.pending = None
        self.age = 0

    def observe(self, text, assistant, scores, boundary=False):
        if assistant:
            offered = set()
            # Inspect each proposed action separately to detect competing referents.
            for clause in re.split(r"(?<=[.!?])\s+|\s+или\s+", assistant):
                if OFFER.search(clause):
                    offered.update(subjects(clause))
            if OFFER.search(assistant):
                offered.update(subjects(assistant))
                self.pending = next(iter(offered)) if len(offered) == 1 else None
                if len(offered) > 1:
                    self.current = None
            if self.pending:
                self.age = 0

        explicit = subjects(text)
        uncertain = re.search(r"\b(?:не знаю|не уверен[а]?|не могу решить|я сомневаюсь)\b",
                              text, re.IGNORECASE)
        short = len(tokens(text)) <= 12
        subject = next(iter(explicit)) if len(explicit) == 1 else None
        if not explicit and short and not uncertain and (AFFIRM.search(text) or DECLINE.search(text)
                                      or PAUSE.search(text) or CONTINUE.search(text)):
            subject = self.pending or (self.current if self.age <= 1 else None)
        action = "unknown"
        # Quoted refusals and discussion of what was said are not requests.
        spoken = unquoted_text(text)
        disavows_request = DISAVOWS_REQUEST.match(spoken)
        if subject:
            self.current = subject
            self.age = 0
            if DECLINE.search(spoken) and not disavows_request:
                action = "decline"
            elif PAUSE.search(text):
                action = "pause"
            elif SLOW.search(text):
                action = "slow"
            elif not uncertain and (AFFIRM.search(text) or CONTINUE.search(text)):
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
            if action in {"continue", "slow"} and AFFIRM.search(text) and not boundary:
                scores["continue_intimacy"] = max(scores.get("continue_intimacy", 0), 0.85)
        return {"subject": subject, "action": action, "current": self.current, "pending": self.pending}


def work_transition(text, understood):
    spoken = unquoted_text(text).strip()
    if explicit_boundary(spoken) or DECLINE.search(spoken):
        return None
    if WORK_SWITCH.search(spoken) and (
            "work" in subjects(spoken)
            or re.search(r"\bк делу\b|\bк работе\b|\bрабочий вопрос\b", spoken, re.I)):
        return "explicit"
    if (understood and understood["subject"] == "work"
            and understood["action"] in {"continue", "slow"} and WORK_CONTINUATION.search(spoken)):
        return "slower" if understood["action"] == "slow" else "continuation"
    return None


class ReactionEngine:
    def __init__(self, classifier, style, rng, *, decay_tone=True, recognize_work=True):
        self.classifier = classifier
        self.rng = rng
        self.style = style
        self.phrases = [phrase for group in style["phrases"].values() for phrase in group]
        self.recent = deque(maxlen=6)
        self.state = ConversationState(decay_tone=decay_tone)
        self.recognize_work = recognize_work
        self.subject_memory = SubjectMemory() if getattr(classifier, "subject_memory", False) else None

    @staticmethod
    def _repeat_group(phrase):
        return phrase.get("ranking", {}).get("repeatGroup") or " ".join(tokens(phrase["text"])[:3])

    def remember_introduction(self, text):
        phrase = next((p for p in self.phrases if p["text"] == text), {"text": text})
        self.recent.append(self._repeat_group(phrase))

    def react(self, text, previous_user="", previous_assistant="", ready_in=None, *, remember=True):
        scores = self.classifier.predict(text, previous_user, previous_assistant)
        raw_boundary_score = scores.get("set_boundary", 0)
        direct_boundary = explicit_boundary(text)
        if direct_boundary:
            scores["set_boundary"] = max(raw_boundary_score, 0.85)
        for label, cue in CUES.items():
            observed = unquoted_text(text) if label == "work" else text
            if re.search(cue, observed, re.IGNORECASE):
                scores[label] = max(scores.get(label, 0), 0.65)
        if "?" in text:
            scores["question"] = max(scores["question"], 0.53)
        relation = "unknown"
        if scores["new_topic"] >= 0.45:
            relation = "new_topic"
        elif scores["correction"] >= 0.45 and previous_assistant:
            relation = "correction"
        elif previous_assistant.rstrip().endswith("?") and len(tokens(text)) <= 6:
            relation = "answer"
        elif previous_assistant and (
            re.match(r"^\s*(а если|а тогда|и ещё|и еще|а как же)\b", text.lower())
            or "@user_overlap" in features(text, previous_user, previous_assistant)
        ):
            relation = "continuation"

        understood = (self.subject_memory.observe(text, previous_assistant, scores, self.state.boundary)
                      if self.subject_memory else None)
        raw_work_score = scores.get("work", 0)
        work_signal = work_transition(text, understood) if self.recognize_work else None
        if work_signal and scores["set_boundary"] < 0.55:
            scores["work"] = max(raw_work_score, 0.82)
        ordinary_decline = bool(understood and understood["action"] == "decline"
                                and understood["subject"] in {"reading", "work"} and not direct_boundary)
        brief_ack = bool(re.fullmatch(
            r"[\s,.!…]*(?:угу|да|ага|понятно|точно|хорошо|верно|спасибо)"
            r"(?:[\s,.!…]+(?:да|точно|вот именно|спасибо(?: тебе)?|понятно))?[\s,.!…]*",
            text, re.IGNORECASE,
        ))
        before = self.state.snapshot()
        signal = self.state.update(scores, relation, ordinary_decline=ordinary_decline, brief_ack=brief_ack)
        after = self.state.snapshot()
        delta = after["distance"] - before["distance"]
        shift = "closer" if delta > 0 else "cooler" if delta < 0 else "steady"

        boundary_acknowledged = self.state.boundary and signal in {"boundary_held", "carry", "tone_expired"} and bool(
            re.fullmatch(r"[\s,.!…]*(?:(?:угу|да)[\s,.!…]+)?спасибо(?: тебе)?[\s,.!…]*",
                         text, re.IGNORECASE)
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
            "annotated": f'{text}\n\n[Я уже сказала: «{chosen["text"]}»]',
        }


# Increment the format when feature extraction or model encoding changes.
WEIGHTS_FORMAT = "lamp-reaction-weights-v2"
LEGACY_WEIGHTS_FORMAT = "lamp-reaction-weights-v1"
DEFAULT_LANGUAGE = "ru"
SUPPORTED_LANGUAGES = frozenset({DEFAULT_LANGUAGE})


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
        "trainingRows": training_rows, "bias": classifier.bias, "weights": classifier.weights,
    }
    encoded = json.dumps(payload, ensure_ascii=False, allow_nan=False,
                         separators=(",", ":"), sort_keys=True).encode("utf-8")
    compressed = gzip.compress(encoded, mtime=0)
    with path.open("xb") as file:
        file.write(compressed)


def load_weights(path, *, expected_language=DEFAULT_LANGUAGE):
    expected_language = primary_language(expected_language)
    with gzip.open(path, "rt", encoding="utf-8") as file:
        payload = json.load(file)
    if not isinstance(payload, dict) or payload.get("format") not in {WEIGHTS_FORMAT, LEGACY_WEIGHTS_FORMAT}:
        raise ValueError("unsupported reaction weights format")
    # Version 1 was shipped only for Russian and has no language field.
    language = (DEFAULT_LANGUAGE if payload["format"] == LEGACY_WEIGHTS_FORMAT
                else primary_language(payload.get("language")))
    if language != expected_language:
        raise ValueError(f"weights are for {language}, requested language is {expected_language}")
    if language not in SUPPORTED_LANGUAGES:
        raise ValueError(f"unsupported analysis language: {language}")
    model = payload.get("model")
    if not isinstance(model, str) or model not in CLASSIFIERS:
        raise ValueError("unknown classifier in reaction weights")
    bias, weights = payload.get("bias"), payload.get("weights")
    if not isinstance(bias, dict) or not isinstance(weights, dict):
        raise ValueError("reaction weights must contain bias and weights objects")
    if bias.keys() != weights.keys() or not set(SEED).issubset(bias):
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
    parser.add_argument("--style", type=Path, default=HERE / "lana-prototype-style.json")
    parser.add_argument("--train", type=Path, action="append", default=[],
                        help="Additional labeled JSONL examples; repeat for multiple files")
    parser.add_argument("--previous-user", default="")
    parser.add_argument("--previous-assistant", default="")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--model", choices=CLASSIFIERS)
    parser.add_argument("--desktop", action="store_true", help="Train from the bundled desktop profile")
    parser.add_argument("--load-weights", type=Path, help="Load ready weights without training")
    parser.add_argument("--language", default=DEFAULT_LANGUAGE, help="Language tag for training or saved weights")
    parser.add_argument("--legacy-tone", action="store_true", help="Keep the old indefinitely sticky tone")
    parser.add_argument("--limit", type=int)
    parser.add_argument("--ready-in", type=float, help="Seconds until the main reply is ready")
    args = parser.parse_args()
    if args.load_weights:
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
                    for label, texts in SEED.items() for text in texts]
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
    style = json.loads(args.style.read_text(encoding="utf-8"))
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
