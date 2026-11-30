# MRemora

Remote desktop for Windows and Linux, written in Java.

MRemora lets you see and control another computer in real time. It has two programs:

- **MRemora Agent** runs on the computer you want to control. It shares the screen and accepts mouse input.
- **MRemora Viewer** runs on your computer. It shows the remote screen and sends your mouse input.

Windows and Linux work both ways: you can control a Linux machine from Windows and the other way round.

> 🚧 Work in progress. It currently works on a local network (LAN) only.

## Planned

- Faster screen updates (only changed parts are sent), compression
- Connecting over the internet through a relay server, with TLS
- Keyboard and clipboard
- Wayland support on Linux

## Install

Download the package for your system from the [Releases](../../releases) page.

**Windows:** run `MRemora-setup-<version>.exe`. No administrator rights needed. If SmartScreen warns you, click "More info" → "Run anyway".

**Linux** (Ubuntu 24.04+ / Debian 13+):

```bash
sudo apt install ./mremora_<version>_amd64.deb
```

## How to use

1. Start **MRemora Agent** on the computer you want to control. It shows its IP address and a 6-digit code. On Windows, allow it through the firewall when asked.
2. Start **MRemora Viewer** on your computer, enter the IP address and the code, and connect.

## Network requirements

- **TCP 7420** to the agent: pairing, control and, as a fallback, the picture.
- **UDP 7420** to the agent (the same port number): the faster picture and mouse channel (protocol v3).

If UDP is blocked from the start, the session simply runs over TCP at full resolution, as before.
If UDP dies in the middle of a session, the picture and the mouse switch to TCP at a reduced resolution (up to 1280×720)
and the viewer overlay says "Problemy z siecią – połączenie przez TCP (obniżona jakość)". When UDP is stable again,
the session returns to it by itself.

Protocol v3 (UDP) is opt-in for now. Until it becomes the default, set this on **both** the agent and the viewer:

```bash
JAVA_TOOL_OPTIONS="-Dmremora.dev.protocolVersion=3"
```

Older agents and viewers (v1, v2) keep working: the two sides use the highest version both speak.

## Run from source

Requires JDK 25 or newer.

```bash
./mvnw -q install -DskipTests
./mvnw -q -pl mremora-agent exec:java      # agent
./mvnw -q -pl mremora-viewer javafx:run    # viewer
```

On Windows use `mvnw.cmd` instead of `./mvnw`.

## License

MIT © 2026 MTech Solutions Mariusz Śmistek
