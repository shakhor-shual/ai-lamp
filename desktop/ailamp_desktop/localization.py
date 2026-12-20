from pathlib import Path
from xml.etree import ElementTree

from PySide6.QtCore import QLibraryInfo, QLocale, QTranslator

LANGUAGES = {
    "en": "English", "ru": "Русский", "pl": "Polski", "de": "Deutsch",
    "fr": "Français", "es": "Español", "el": "Ελληνικά",
}

# Desktop-only labels, in LANGUAGES order. Shared labels come from Android.
DESKTOP = {
    "wizard_model_default": (
        "Model ID (optional, defaults to “default”)",
        "ID модели (необязательно, по умолчанию «default»)",
        "ID modelu (opcjonalne, domyślnie „default”)",
        "Modell-ID (optional, Standard: „default“)",
        "Identifiant du modèle (facultatif, « default » par défaut)",
        "ID del modelo (opcional, «default» por defecto)",
        "ID μοντέλου (προαιρετικό, προεπιλογή «default»)",
    ),
    "softether_present": ("SoftEther VPN Server is installed", "SoftEther VPN Server установлен",
                          "SoftEther VPN Server jest zainstalowany", "SoftEther VPN Server ist installiert",
                          "SoftEther VPN Server est installé", "SoftEther VPN Server está instalado",
                          "Το SoftEther VPN Server είναι εγκατεστημένο"),
    "close_panel": ("Close panel", "Закрыть панель", "Zamknij panel", "Panel schließen",
                    "Fermer le panneau", "Cerrar panel", "Κλείσιμο πίνακα"),
    "wizard_title": ("AI-Lamp setup assistant", "Помощник начальной настройки AI-Lamp",
                     "Kreator konfiguracji AI-Lamp", "AI-Lamp-Einrichtungsassistent",
                     "Assistant de configuration d’AI-Lamp", "Asistente de configuración de AI-Lamp",
                     "Οδηγός αρχικής ρύθμισης AI-Lamp"),
    "wizard_next": ("Next", "Далее", "Dalej", "Weiter", "Suivant", "Siguiente", "Επόμενο"),
    "wizard_model_hint": (
        "Choose a provider. You can load its model list or enter the model ID yourself.",
        "Выберите провайдера. Модель можно найти в каталоге или ввести её ID вручную.",
        "Wybierz dostawcę. Możesz pobrać katalog modeli lub wpisać identyfikator ręcznie.",
        "Wähle einen Anbieter. Du kannst seine Modellliste laden oder die Modell-ID eingeben.",
        "Choisissez un fournisseur. Chargez son catalogue ou saisissez l’identifiant du modèle.",
        "Elige un proveedor. Puedes cargar su catálogo o introducir el ID del modelo.",
        "Επίλεξε πάροχο. Φόρτωσε τον κατάλογο ή πληκτρολόγησε το αναγνωριστικό μοντέλου.",
    ),
    "desktop_intro_nanobot_query": (
        "What is NanoBot (%1$s), and how do I get started with AI-Lamp Desktop (%2$s) on Linux or Windows? Use these projects as sources.",
        "Что такое NanoBot (%1$s) и как начать работу с AI-Lamp Desktop (%2$s) на Linux или Windows? Используй эти проекты как источники.",
        "Czym jest NanoBot (%1$s) i jak zacząć korzystać z AI-Lamp Desktop (%2$s) na Linuksie lub Windows? Skorzystaj z tych projektów jako źródeł.",
        "Was ist NanoBot (%1$s) und wie starte ich mit AI-Lamp Desktop (%2$s) unter Linux oder Windows? Nutze diese Projekte als Quellen.",
        "Qu’est-ce que NanoBot (%1$s) et comment commencer avec AI-Lamp Desktop (%2$s) sous Linux ou Windows ? Utilise ces projets comme sources.",
        "¿Qué es NanoBot (%1$s) y cómo empiezo a usar AI-Lamp Desktop (%2$s) en Linux o Windows? Usa estos proyectos como fuentes.",
        "Τι είναι το NanoBot (%1$s) και πώς ξεκινώ με το AI-Lamp Desktop (%2$s) σε Linux ή Windows; Χρησιμοποίησε αυτά τα έργα ως πηγές.",
    ),
    "desktop_intro_api_key_query": (
        "How do I get an OpenRouter API key without a card and try a free model in AI-Lamp Desktop on Linux or Windows? Project: %1$s.",
        "Как получить API-ключ OpenRouter без карты и попробовать бесплатную модель в AI-Lamp Desktop на Linux или Windows? Проект: %1$s.",
        "Jak uzyskać klucz API OpenRouter bez karty i wypróbować darmowy model w AI-Lamp Desktop na Linuksie lub Windows? Projekt: %1$s.",
        "Wie erstelle ich ohne Kreditkarte einen OpenRouter-API-Schlüssel und teste ein kostenloses Modell in AI-Lamp Desktop unter Linux oder Windows? Projekt: %1$s.",
        "Comment obtenir une clé API OpenRouter sans carte et essayer un modèle gratuit dans AI-Lamp Desktop sous Linux ou Windows ? Projet : %1$s.",
        "¿Cómo obtengo una clave API de OpenRouter sin tarjeta y pruebo un modelo gratuito en AI-Lamp Desktop para Linux o Windows? Proyecto: %1$s.",
        "Πώς αποκτώ κλειδί API OpenRouter χωρίς κάρτα και δοκιμάζω ένα δωρεάν μοντέλο στο AI-Lamp Desktop για Linux ή Windows; Έργο: %1$s.",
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
