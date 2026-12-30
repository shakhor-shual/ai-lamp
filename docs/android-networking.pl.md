# Sieć i VPN na Androidzie

[English](android-networking.en.md) · [Русский](android-networking.md)

Otwórz **Moi asystenci**, aby zarządzać urządzeniami grupy i oznaczyć bieżącą sieć Wi-Fi jako zaufaną. Aby dołączyć, wybierz znalezione urządzenie lub podaj jego adres, a następnie wpisz PIN wyświetlony na urządzeniu należącym do grupy. AI-Lamp sprawdza zapamiętane adresy przez TCP i może szukać nowych adresów w bieżącej podsieci LAN lub VPN. Otwarcie menu bocznego odświeża dostępność.

Domyślne porty TCP to 54321 dla wykrywania i przesyłania profili oraz 8768 dla WebUI i zdalnego zarządzania. Usługa lokalnego asystenta może działać także wtedy, gdy port LAN jest niedostępny.

## Profile VPN

W sekcji **Zasoby i usługi → Połączenia VPN** wybierz jeden profil. Uruchom go przyciskiem VPN w menu bocznym.

- **Klient SoftEther.** Podaj dane istniejącego serwera. VPN musi umożliwiać komunikację między urządzeniami grupy.
- **Serwer WireGuard.** Ustaw adres lub nazwę hosta oraz port dostępne dla klientów. Wybierz dostępne zaufane urządzenie grupy i wyślij mu profil klienta. Pojawi się on w ustawieniach połączeń VPN na tym urządzeniu.
- **Klient WireGuard.** Wybierz otrzymany profil i uruchom tunel. Jeżeli nazwa wskazuje kilka adresów IPv4 i IPv6, klient może wypróbować różne adresy.

Aby sprawdzić trasę przez VPN, tymczasowo wyłącz zaufanie do bieżącej sieci Wi-Fi i sprawdź dostępność grupy w tunelu. Zielony wskaźnik pokazuje stan profilu VPN. Dostęp do usługi sprawdzisz, otwierając zdalny czat.

## Dynamiczny DNS

Na urządzeniu z serwerem WireGuard wybierz jeden aktywny profil DuckDNS, No-IP lub deSEC w sekcji **Zasoby i usługi → Dynamiczny DNS**. Użyj nazwy hosta zarejestrowanej wcześniej u dostawcy. AI-Lamp aktualizuje rekord IPv4 za pośrednictwem dostawcy, a IPv6 publikuje, gdy łącze ma odpowiedni publiczny adres. Połączenia przychodzące wymagają dostępnego adresu i portu. Sama aktualizacja DNS nie umożliwi dostępu przez CGNAT.

Zobacz [zdalne zarządzanie](android-remote-management.pl.md) oraz [przechowywanie danych](android-database-storage.pl.md).
