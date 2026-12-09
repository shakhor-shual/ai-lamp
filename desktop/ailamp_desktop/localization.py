from pathlib import Path
from xml.etree import ElementTree

from PySide6.QtCore import QLibraryInfo, QLocale, QTranslator

LANGUAGES = {
    "en": "English", "ru": "Русский", "pl": "Polski", "de": "Deutsch",
    "fr": "Français", "es": "Español", "el": "Ελληνικά",
}

# Desktop-only labels, in LANGUAGES order. Shared labels come from Android.
DESKTOP = {
    "desktop_intro_nanobot_query": (
        "I am new to AI agents and use AI-Lamp Desktop on Linux or Windows. Open the AI-Lamp Desktop README section directly (%2$s) and read the NanoBot project page (%1$s). Explain in plain language what NanoBot does, give practical examples, and show how to get started with the AI-Lamp Desktop setup wizard. Keep the guidance specific to the desktop version.",
        "Я новичок в ИИ-агентах и пользуюсь AI-Lamp Desktop на Linux или Windows. Открой по прямой ссылке раздел AI-Lamp Desktop в README проекта (%2$s) и прочитай страницу NanoBot (%1$s). Простыми словами объясни, что умеет NanoBot, приведи примеры и расскажи, как начать работу через мастер настройки AI-Lamp Desktop. Дай инструкцию именно для компьютера.",
        "Dopiero poznaję agentów AI i używam AI-Lamp Desktop na Linuksie lub Windows. Otwórz bezpośrednio sekcję AI-Lamp Desktop w README (%2$s) i przeczytaj stronę NanoBot (%1$s). Wyjaśnij prostym językiem możliwości NanoBota, podaj przykłady i opisz pierwszą konfigurację w kreatorze wersji desktopowej.",
        "Ich bin neu bei KI-Agenten und nutze AI-Lamp Desktop unter Linux oder Windows. Öffne den Abschnitt AI-Lamp Desktop in der README direkt (%2$s) und lies die NanoBot-Projektseite (%1$s). Erkläre einfach, was NanoBot kann, nenne Beispiele und beschreibe den Einstieg mit dem Einrichtungsassistenten der Desktop-Version.",
        "Je débute avec les agents IA et j’utilise AI-Lamp Desktop sous Linux ou Windows. Ouvre directement la section AI-Lamp Desktop du README (%2$s) et consulte la page NanoBot (%1$s). Explique simplement ce que sait faire NanoBot, donne des exemples et décris la prise en main avec l’assistant de configuration de la version de bureau.",
        "Estoy empezando con los agentes de IA y uso AI-Lamp Desktop en Linux o Windows. Abre directamente la sección AI-Lamp Desktop del README (%2$s) y consulta la página de NanoBot (%1$s). Explica con palabras sencillas qué puede hacer NanoBot, da ejemplos y describe cómo empezar con el asistente de configuración de escritorio.",
        "Είμαι αρχάριος στους πράκτορες AI και χρησιμοποιώ το AI-Lamp Desktop σε Linux ή Windows. Άνοιξε απευθείας την ενότητα AI-Lamp Desktop στο README (%2$s) και διάβασε τη σελίδα του NanoBot (%1$s). Εξήγησε απλά τι κάνει το NanoBot, δώσε παραδείγματα και περιέγραψε τα πρώτα βήματα στον οδηγό ρύθμισης της έκδοσης για υπολογιστές.",
    ),
    "desktop_intro_api_key_query": (
        "How do I create an OpenRouter API key without a card and try a free model in AI-Lamp Desktop on Linux or Windows? Include the official OpenRouter keys page. Explain how to choose OpenRouter in the desktop setup wizard, paste the key, fetch the model list, and select and test a free model. Open the AI-Lamp Desktop README section directly: %1$s.",
        "Как создать API-ключ OpenRouter без карты и попробовать бесплатную модель в AI-Lamp Desktop на Linux или Windows? Дай ссылку на официальную страницу ключей OpenRouter. Объясни, как в мастере настройки на компьютере выбрать OpenRouter, вставить ключ, загрузить список моделей, выбрать и проверить бесплатную модель. Открой по прямой ссылке раздел AI-Lamp Desktop в README проекта: %1$s.",
        "Jak utworzyć klucz API OpenRouter bez karty i wypróbować darmowy model w AI-Lamp Desktop na Linuksie lub Windows? Podaj oficjalną stronę kluczy. Wyjaśnij, jak w kreatorze wybrać OpenRouter, wkleić klucz, pobrać listę i przetestować darmowy model. Otwórz bezpośrednio sekcję AI-Lamp Desktop w README: %1$s.",
        "Wie erstelle ich ohne Kreditkarte einen OpenRouter-API-Schlüssel und teste ein kostenloses Modell in AI-Lamp Desktop unter Linux oder Windows? Verlinke die offizielle Schlüsselseite. Erkläre die Schritte im Assistenten: OpenRouter auswählen, Schlüssel einfügen, Modellliste laden und ein kostenloses Modell testen. Öffne den Abschnitt AI-Lamp Desktop in der README direkt: %1$s.",
        "Comment créer une clé API OpenRouter sans carte et essayer un modèle gratuit dans AI-Lamp Desktop sous Linux ou Windows ? Indique la page officielle des clés. Explique comment choisir OpenRouter dans l’assistant, coller la clé, charger le catalogue et tester un modèle gratuit. Ouvre directement la section AI-Lamp Desktop du README : %1$s.",
        "¿Cómo creo una clave API de OpenRouter sin tarjeta y pruebo un modelo gratuito en AI-Lamp Desktop en Linux o Windows? Incluye la página oficial de claves. Explica cómo elegir OpenRouter en el asistente, pegar la clave, cargar el catálogo y probar un modelo gratuito. Abre directamente la sección AI-Lamp Desktop del README: %1$s.",
        "Πώς δημιουργώ κλειδί API OpenRouter χωρίς κάρτα και δοκιμάζω ένα δωρεάν μοντέλο στο AI-Lamp Desktop για Linux ή Windows; Δώσε την επίσημη σελίδα κλειδιών. Εξήγησε πώς να επιλέξω OpenRouter στον οδηγό, να επικολλήσω το κλειδί, να φορτώσω τον κατάλογο και να δοκιμάσω δωρεάν μοντέλο. Άνοιξε απευθείας την ενότητα AI-Lamp Desktop στο README: %1$s.",
    ),
    "desktop_intro_body": (
        "AI-Lamp runs NanoBot on this computer. Use the AI-Lamp icon on the right to open agent settings, app preferences and service diagnostics.",
        "AI-Lamp запускает NanoBot на этом компьютере. Значок AI-Lamp справа открывает настройки агента, настройки приложения и диагностику сервисов.",
        "AI-Lamp uruchamia NanoBot na tym komputerze. Ikona AI-Lamp po prawej otwiera ustawienia agenta, aplikacji i diagnostykę usług.",
        "AI-Lamp führt NanoBot auf diesem Computer aus. Das AI-Lamp-Symbol rechts öffnet die Agenten- und App-Einstellungen sowie die Dienstdiagnose.",
        "AI-Lamp exécute NanoBot sur cet ordinateur. L’icône AI-Lamp à droite ouvre les réglages de l’agent et de l’application, ainsi que le diagnostic des services.",
        "AI-Lamp ejecuta NanoBot en este equipo. El icono de AI-Lamp a la derecha abre los ajustes del agente y de la aplicación, y el diagnóstico de servicios.",
        "Το AI-Lamp εκτελεί το NanoBot σε αυτόν τον υπολογιστή. Το εικονίδιο AI-Lamp στα δεξιά ανοίγει τις ρυθμίσεις πράκτορα, εφαρμογής και τα διαγνωστικά υπηρεσιών.",
    ),
    "browser_unavailable": ("Microsoft WebView2 is unavailable on this system.", "Microsoft WebView2 недоступен. Установите WebView2 Runtime.", "Microsoft WebView2 jest niedostępny w tym systemie.", "Microsoft WebView2 ist auf diesem System nicht verfügbar.", "Microsoft WebView2 est indisponible sur ce système.", "Microsoft WebView2 no está disponible en este sistema.", "Το Microsoft WebView2 δεν είναι διαθέσιμο σε αυτό το σύστημα."),
    "diag_result": ("Result", "Результат", "Wynik", "Ergebnis", "Résultat", "Resultado", "Αποτέλεσμα"),
    "diag_mcp_cwd": ("Working directory is missing", "Рабочий каталог не найден", "Brak katalogu roboczego", "Arbeitsverzeichnis fehlt", "Dossier de travail introuvable", "No se encuentra la carpeta de trabajo", "Ο φάκελος εργασίας λείπει"),
    "diag_mcp_command": ("Command is unavailable", "Команда недоступна", "Polecenie jest niedostępne", "Befehl ist nicht verfügbar", "Commande indisponible", "Comando no disponible", "Η εντολή δεν είναι διαθέσιμη"),
    "diag_mcp_local": ("Command and working directory found", "Команда и рабочий каталог найдены", "Znaleziono polecenie i katalog roboczy", "Befehl und Arbeitsverzeichnis gefunden", "Commande et dossier de travail trouvés", "Se encontraron el comando y la carpeta de trabajo", "Βρέθηκαν η εντολή και ο φάκελος εργασίας"),
    "gateway_start": ("Start Gateway", "Запустить Gateway", "Uruchom Gateway", "Gateway starten", "Démarrer Gateway", "Iniciar Gateway", "Εκκίνηση Gateway"),
    "gateway_stop": ("Stop Gateway", "Остановить Gateway", "Zatrzymaj Gateway", "Gateway beenden", "Arrêter Gateway", "Detener Gateway", "Διακοπή Gateway"),
    "lan_title": ("Transfer over local network", "Перенос по локальной сети", "Transfer przez sieć lokalną", "Übertragung im lokalen Netzwerk", "Transfert sur le réseau local", "Transferencia por la red local", "Μεταφορά μέσω τοπικού δικτύου"),
    "lan_disconnected": ("No local network connection", "Нет подключения к локальной сети", "Brak połączenia z siecią lokalną", "Keine Verbindung zum lokalen Netzwerk", "Aucune connexion au réseau local", "Sin conexión a la red local", "Δεν υπάρχει σύνδεση στο τοπικό δίκτυο"),
    "lan_search": ("Looking for AI-Lamp on the local network…", "Ищем AI-Lamp в локальной сети…", "Wyszukiwanie AI-Lamp w sieci lokalnej…", "AI-Lamp wird im lokalen Netzwerk gesucht…", "Recherche d’AI-Lamp sur le réseau local…", "Buscando AI-Lamp en la red local…", "Αναζήτηση AI-Lamp στο τοπικό δίκτυο…"),
    "unpair": ("Remove pairing", "Удалить сопряжение", "Usuń sparowanie", "Kopplung entfernen", "Dissocier", "Desvincular", "Κατάργηση σύζευξης"),
    "menu": ("AI-Lamp menu", "Меню AI-Lamp", "Menu AI-Lamp", "AI-Lamp-Menü", "Menu AI-Lamp", "Menú de AI-Lamp", "Μενού AI-Lamp"),
    "data": ("Open data folder", "Открыть папку данных", "Otwórz folder danych", "Datenordner öffnen", "Ouvrir le dossier de données", "Abrir carpeta de datos", "Άνοιγμα φακέλου δεδομένων"),
    "reload": ("Reload NanoBot", "Перезагрузить NanoBot", "Odśwież NanoBot", "NanoBot neu laden", "Recharger NanoBot", "Recargar NanoBot", "Επαναφόρτωση NanoBot"),
    "loading": ("Starting NanoBot…", "Запускаю NanoBot…", "Uruchamianie NanoBot…", "NanoBot wird gestartet…", "Démarrage de NanoBot…", "Iniciando NanoBot…", "Εκκίνηση NanoBot…"),
    "page_failed": ("Could not open NanoBot.", "Не удалось открыть интерфейс NanoBot.", "Nie udało się otworzyć NanoBot.", "NanoBot konnte nicht geöffnet werden.", "Impossible d’ouvrir NanoBot.", "No se pudo abrir NanoBot.", "Δεν ήταν δυνατό το άνοιγμα του NanoBot."),
    "gateway_failed": ("NanoBot is unavailable. Check gateway.log.", "NanoBot недоступен. Проверьте gateway.log.", "NanoBot jest niedostępny. Sprawdź gateway.log.", "NanoBot ist nicht verfügbar. Prüfen Sie gateway.log.", "NanoBot est indisponible. Consultez gateway.log.", "NanoBot no está disponible. Consulte gateway.log.", "Το NanoBot δεν είναι διαθέσιμο. Ελέγξτε το gateway.log."),
    "log": ("Open log", "Открыть журнал", "Otwórz dziennik", "Protokoll öffnen", "Ouvrir le journal", "Abrir registro", "Άνοιγμα αρχείου καταγραφής"),
    "running": ("Running", "Запущен", "Uruchomiony", "Läuft", "En cours d’exécution", "En ejecución", "Σε λειτουργία"),
    "stopped": ("Stopped", "Остановлен", "Zatrzymany", "Beendet", "Arrêté", "Detenido", "Εκτός λειτουργίας"),
    "already_open": ("AI-Lamp is already open or its settings folder is unavailable.", "AI-Lamp уже открыт или папка настроек недоступна.", "AI-Lamp jest już otwarty lub folder ustawień jest niedostępny.", "AI-Lamp ist bereits geöffnet oder der Einstellungsordner ist nicht verfügbar.", "AI-Lamp est déjà ouvert ou son dossier de paramètres est inaccessible.", "AI-Lamp ya está abierto o su carpeta de ajustes no está disponible.", "Το AI-Lamp είναι ήδη ανοιχτό ή ο φάκελος ρυθμίσεων δεν είναι διαθέσιμος."),
}


def android_strings(language: str) -> dict[str, str]:
    directory = "values" if language == "en" else f"values-{language}"
    path = Path(__file__).resolve().parents[2] / "app/src/main/res" / directory / "strings.xml"
    return {
        item.attrib["name"]: "".join(item.itertext()).replace(r"\'", "'")
        for item in ElementTree.parse(path).findall("string")
    }


class Localization:
    def __init__(self, app):
        self.app = app
        self.qt = QTranslator(app)
        self.english = android_strings("en")

    def select(self, language: str) -> None:
        selected = language or QLocale.system().name().split("_")[0]
        self.language = selected if selected in LANGUAGES else "en"
        self.strings = self.english | android_strings(self.language)
        self.app.removeTranslator(self.qt)
        translations = QLibraryInfo.path(QLibraryInfo.LibraryPath.TranslationsPath)
        if self.qt.load(f"qtbase_{self.language}", translations):
            self.app.installTranslator(self.qt)

    def text(self, key: str) -> str:
        if key in DESKTOP:
            return DESKTOP[key][list(LANGUAGES).index(self.language)]
        return self.strings[key]
