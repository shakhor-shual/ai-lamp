# Android networking and VPN

[Русский](android-networking.md) · [Polski](android-networking.pl.md)

Open **My assistants** to manage group devices and trust the current Wi-Fi network. To join, find the device or enter its address, then enter the group PIN displayed by an existing member. AI-Lamp checks saved addresses over TCP and can search the current LAN or VPN subnet for changed addresses. Opening the drawer refreshes availability.

For troubleshooting, check TCP 54321 for discovery and profile transfer, and TCP 8768 for WebUI and remote management. These are the default ports. A local assistant can keep running while its LAN listener is unavailable.

## VPN profiles

Open **Resources and services → VPN connections**. Select one profile and use the drawer's VPN button to start it.

- **SoftEther client.** Enter the details of an existing server. The VPN network must route traffic between group devices.
- **WireGuard server.** Configure an address or hostname and port reachable by the clients. Choose a reachable trusted group device and send it a client profile. The profile appears under VPN connections on that device.
- **WireGuard client.** Select the received profile and start the tunnel. A hostname can resolve to several IPv4 and IPv6 endpoints, which the client can try.

To test the VPN route, temporarily switch off trust for the current Wi-Fi and check whether group devices are reachable through the tunnel. A green VPN indicator confirms the profile state. Open a remote chat to check end-to-end access.

## Dynamic DNS

Under **Resources and services → Dynamic DNS**, choose an active DuckDNS, No-IP or deSEC profile on the WireGuard server device. Use a hostname you already manage at the provider. AI-Lamp updates the IPv4 record through the provider and publishes IPv6 when the selected uplink has a suitable public address. DDNS keeps the hostname current. Inbound access still requires a reachable address and an open route to the port, including when the uplink uses CGNAT.

See [remote management](android-remote-management.en.md) and [storage](android-database-storage.en.md).
