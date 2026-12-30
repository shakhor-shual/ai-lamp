# Android remote management

[Русский and detailed API reference](android-remote-management.md) · [Polski](android-remote-management.pl.md)

1. On a device already in the group, open **My assistants**, expand the group section and display the group connection PIN.
2. On the joining device, select **Add device**, select a discovered device or enter its address, then enter the PIN.
3. Choose an available assistant in the drawer. An assistant that is currently stopped can be started on a selected device. If its profile needs to be copied, wait for the transfer and the new gateway to be ready.

The remote WebView has its own session. The top bar switches between the two opened chats and lets you close the remote one. Voice input and playback use the device in your hands. Supported assistant settings apply to the selected device and profile. Availability of a device and readiness of its assistant are tracked separately.

The WebUI proxy serves the management API under `/_ailamp/api/v1`. Trusted devices authenticate to obtain an administrative session. The remote WebUI uses a separate session tied to the active profile. A browser chat connection alone confers no management rights. The registry checks known addresses over TCP and can refresh presence and agent lists on LAN or VPN.

See [networking and VPN](android-networking.en.md) and the [endpoint reference](android-remote-management.md#основные-операции-api).
