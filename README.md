# monster-proxy

Your contacts of mycontact.monster over **CardDAV** and **LDAP**, served from your own computer. The proxy logs in with
a *proxy key*, syncs your end-to-end encrypted data like the app does, opens it here and answers your programs
(Thunderbird, Apple Contacts, Evolution, DAVx⁵, mail programs, desk phones on this machine) on `127.0.0.1`. Our
server never sees your contacts in plain text for this, and the proxy keeps serving its encrypted local copy when the
service or the internet is down (for at most 30 days, see [Security](#security)).

Phase 1: this computer only, private accounts, read-only. Phase 2: [LAN mode](#lan-mode) with per-device passwords
and TLS (self-signed, your own certificate files, or Let's Encrypt), [desk phone directories](#desk-phones). Phase 3:
[changing your own contacts](#writing-own-contacts) over CardDAV, with a key that may and only for the passwords you
allow (design: `docs/local-proxy-draft.md` §11 in the server repository). **Company mode** (a company API key instead
of a proxy key): see [Company mode](#company-mode).

MIT licensed (`LICENSE`). Java 17 or newer.

## What it serves

Exactly what your account sees in the app, grouped by your address books (you choose which ones on the status page;
default: all, also those added later):

- your own card (in your first address book),
- received contacts: only with a mailbox key signed by their owner, checked against the pinned key fingerprints
  (key changes only through rotation statements), with your additions (an own contact linked to them) merged in;
  an individual mail address someone gave you comes from their signed key, one not given to you is left out,
- your own contacts, with photos,
- shared phonebooks you are a member of (each its own address book, merged as in the web).

A read key never writes: it cannot change, share or delete anything (the server enforces it). A key made with "may
change own contacts" also creates, changes and deletes your **own** contacts and their photos, nothing else (see
[Writing own contacts](#writing-own-contacts)). Neither writes the connection list, and the inbox is only read; the
apps process it.

## Get a proxy key

In the app or on the web: **Settings → Local proxies → New proxy key**. It looks like `mcp_<id>.<secret>` and is
shown once. Whoever has it can read your contacts (like a phone with the app); revoke it there when you stop using a
proxy. Choose there whether it may change your own contacts (the scope, fixed when the key is made; make a new key to
change it); the status page shows it ("may change own contacts" or "read only").

## Run

    java -jar monster-proxy-0.8.0-all.jar                 # serve (default), state in ~/.local/state/monster-proxy

Then open the status page **http://127.0.0.1:8380/**, log in with user `admin` and the admin password, paste the
proxy key and choose the address books. Two passwords are made at the first start:

    java -jar monster-proxy-0.8.0-all.jar page            # the status page: address, user admin, admin password (<state>/admin-password)
    java -jar monster-proxy-0.8.0-all.jar password        # the local password for your programs (<state>/local-password)

The **local password reads** contacts (CardDAV, LDAP, the desk phone files, from this computer), and changes your own
contacts over CardDAV only if you switch that on (see [Writing own contacts](#writing-own-contacts)); it never opens
the status page, so a program that keeps it in its settings cannot change the key, the devices or the LAN settings.
The **admin password** opens the status page only (it reads no contacts). Your programs use user `monster` and the
local password:

| | |
|---|---|
| CardDAV | `http://127.0.0.1:8380/dav/` (discovery via `/.well-known/carddav`); one address book: `http://127.0.0.1:8380/dav/books/<id>/` |
| LDAP | `ldap://127.0.0.1:3890`, base `ou=contacts,dc=mycontact,dc=monster` (all contacts once) or `ou=<id>,ou=books,dc=mycontact,dc=monster` (one address book); bind DN anything, e.g. `cn=monster` |
| Desk phones | `http://127.0.0.1:8380/dav/phonebook/yealink.xml`, `snom.xml`, `grandstream.xml` (see [Desk phones](#desk-phones)) |

Options: `--state DIR`, `--port N` (HTTP, default 8380), `--ldap-port N` (default 3890, 0 = off), `--server URL`
(default https://mycontact.monster), `--listen ADDRESS` (default 127.0.0.1; another address only with LAN mode on, or
in a container, see [Docker](#docker)). Other commands: `set-key` (reads the key from stdin, logs in, syncs), `sync`
(once, prints what it has), `password`, `page`, `version`. Environment: `MONSTER_STATE_DIR`, `MONSTER_SERVER`,
`MONSTER_PROXY_KEY` (taken at start; for Docker), `MONSTER_PROXY_PORT`, `MONSTER_PROXY_LDAP_PORT`,
`MONSTER_PROXY_LISTEN` (as `--listen`; both given: they must agree), `MONSTER_PROXY_CONTAINER`.

It syncs at start, every 5 minutes, and right away when the server's live channel says something changed. The status
page shows "as of <time>" and errors (a revoked key, the server not reachable: then it serves the local copy).

### Start with the system (Linux)

`packaging/monster-proxy.service` is a systemd user unit (instructions inside):

    systemctl --user enable --now monster-proxy

systemd makes the state folder (`StateDirectory=monster-proxy`, mode 0700) and tells the proxy
(`MONSTER_STATE_DIR=%S/monster-proxy`, i.e. `~/.local/state/monster-proxy`); the commands then need the same folder,
e.g. `monster-proxy page --state ~/.local/state/monster-proxy`.

### Linux package

`sh packaging/deb.sh` builds a `.deb` with jpackage (bundled Java runtime, installs `/opt/monster-proxy/bin/monster-proxy`);
it needs `dpkg-deb` and `fakeroot`. `TYPE=rpm sh packaging/deb.sh` builds an `.rpm` (needs `rpmbuild`). The command it
runs:

    jpackage --type deb --name monster-proxy --app-version 0.8.0 --input <dir with monster-proxy.jar> \
      --main-jar monster-proxy.jar --main-class monster.mycontact.proxy.Main --install-dir /opt \
      --add-modules java.base,java.net.http,java.xml,java.logging,java.naming,java.security.sasl,java.management,jdk.httpserver,jdk.crypto.ec,jdk.unsupported,java.sql

### macOS and Windows

`TYPE=dmg sh packaging/deb.sh` (on a Mac) and `TYPE=msi sh packaging/deb.sh` (on Windows with Git Bash and the WiX
Toolset 3) build installers with a bundled runtime. They are **not signed** yet (no Apple Developer account and no
code-signing certificate so far): macOS and Windows warn before installing them. The public repository's release
workflow (`.github/workflows/release.yml`) builds them on a tag `v<version>` and attaches them to a GitHub release:
`monster-proxy-<v>-all.jar`, the `.deb`, `monster-proxy-<v>-macos-arm64.dmg` and `monster-proxy-<v>-macos-x86_64.dmg`,
the `.msi`, and `SHA256SUMS`. Each file has a build provenance attestation; check one with

    gh attestation verify <file> -R gongsearch/monster-proxy

### Docker

    sh docker/build.sh                                    # builds monster-proxy:0.8.0 locally
    docker run -d --name monster-proxy --network host -v monster-proxy:/data monster-proxy:0.8.0

With `--network host` it listens on the host's 127.0.0.1 (nothing else to set). Without host networking (bridged), opt
in to container mode and publish the ports on 127.0.0.1 only:

    docker run -d --name monster-proxy -v monster-proxy:/data -e MONSTER_PROXY_LISTEN=0.0.0.0 -e MONSTER_PROXY_CONTAINER=1 \
      -p 127.0.0.1:8380:8380 -p 127.0.0.1:3890:3890 monster-proxy:0.8.0

Then the host's clients reach the proxy from the container's default gateway; that address (and only that one, read
from the container's routing table at start) counts as "this computer" for the status page and the local password,
and only while LAN mode is off. The start output says so. Never set `MONSTER_PROXY_CONTAINER` with host networking or
outside a container: there the default gateway is your router. Without it, a non-loopback listen address is refused
unless LAN mode is on (then clients from elsewhere need a device password). The passwords:
`docker exec monster-proxy java -jar /opt/monster-proxy/monster-proxy.jar page` (status page) and `… password`
(programs).

## LAN mode

For desk phones and other computers in your network. Switch it on on the status page (or `--lan`,
`MONSTER_PROXY_LAN=1`); the settings are kept in the state folder (`lan.json`).

- **HTTPS on port 8443 and LDAPS on port 6360** on all addresses (`--https-port`, `--ldaps-port` (0 = off),
  `--lan-address`). CardDAV: `https://<this computer>:8443/dav/`, LDAP: `ldaps://<this computer>:6360`.
- **A password per device.** Status page → Devices → *Add a device*: its password is shown once (user `monster`).
  Revoke one there and only that device is locked out. Headless: `device-add <name>`, `devices`, `device-revoke <id>`
  (they work on a running proxy). The **local password works from this computer only**, never from the LAN, and the
  **status page is reachable from this computer only** (`http://127.0.0.1:8380/`, user `admin` and the admin password;
  from elsewhere use an SSH tunnel).
  Device passwords are random (about 115 bits) and stored only as `HMAC-SHA256("monster-proxy:device", password)` in
  `devices.json` (0600); a slow hash would add nothing against guessing such passwords and only cost time on every
  request.
- **Plain HTTP and LDAP in the LAN** (ports 8380 and 3890) only if you switch them on as well (`--lan-plain`), for desk
  phones that cannot do TLS. Then passwords and contacts cross your network unencrypted; the page says so.
- **The certificate**, one of three (status page → Certificate):
  - *self-signed* (default): made at the first LAN start for this computer's name and addresses (`tls-cert.pem`,
    `tls-key.pem` 0600 in the state folder; RSA 2048, 10 years). Clients ask whether to trust it: compare the SHA-256
    fingerprint the status page and the start output show. *Make a new self-signed certificate* replaces it.
  - *your own files*: a PEM full chain and key, e.g. certbot's `fullchain.pem` / `privkey.pem` or acme.sh's, with any
    DNS plugin you like (`--tls-chain`, `--tls-key`, `MONSTER_PROXY_TLS_CHAIN`, `MONSTER_PROXY_TLS_KEY`). Checked every
    minute and reloaded when they change, without a restart. The page shows name, issuer and expiry, and warns when the
    key file is readable by other users. If they do not load, the self-signed one is served and the page says why.
  - *Let's Encrypt* (built-in ACME client, acme4j): a domain whose DNS points to this computer's LAN address (e.g.
    `contacts.example.com`), a contact address (optional), and Let's Encrypt, its staging, or another ACME directory
    URL. Proved by **DNS-01 through RFC 2136** (a dynamic update of `_acme-challenge.<domain>` signed with a TSIG key:
    DNS server, zone, key name, algorithm, secret; works with BIND, Knot, PowerDNS and DNS hosts that offer RFC 2136),
    the right choice in a LAN, since nothing needs to be reachable from the internet. The proxy adds its TXT value and
    afterwards deletes only that value. Use hmac-sha256 (or sha512); the page warns about hmac-md5 and hmac-sha1.
    Limit the key to that one name, e.g. in BIND:

        key "acme-key" { algorithm hmac-sha256; secret "<tsig-keygen -a hmac-sha256 acme-key>"; };
        zone "example.com" {
            type primary; file "example.com.zone";
            update-policy { grant acme-key name _acme-challenge.contacts.example.com. TXT; };
        };
 **HTTP-01** only if port 80 of
    the domain reaches this computer from the internet (the proxy answers the challenge on the port you give, e.g. 8088
    with your router forwarding 80 to it). Renewed 30 days before expiry (checked daily) and swapped in without a
    restart; errors show on the page, and until a certificate exists the self-signed one is served. With fewer than 7
    days left (or expired) the page warns and the renewal is tried every 6 hours. Kept in the state
    folder: `acme-account.pem` (the ACME account key), `acme-cert.pem`, `acme-key.pem`, `acme-tsig-secret` (all 0600;
    the TSIG secret is never shown again).
- In a Docker container LAN mode needs host networking (`--network host`), so the proxy sees the clients' addresses.

## Writing own contacts

With a key of scope "may change own contacts", CardDAV programs (Thunderbird, Apple Contacts, Evolution, DAVx⁵) can
create, change and delete your **own contacts** (the ones you made, in your address books), as the app does:

- **A switch per password, off by default.** Status page → *For your programs* → *Allow writing* for the local password,
  and next to each device in *Devices* for that device's password. Without it the password only reads (403 "Writing is
  switched off for this password"). The address books show write privileges (`current-user-privilege-set`) only to a
  password that may write, and only for your own address books and your own contacts in them. Forgetting the key, or a
  key of another account, switches all of them off again.
- **What can be changed.** Own contacts only. Received contacts (other people's cards), your own card (profile),
  shared phonebooks, contact groups, the address books themselves (PROPPATCH, MKCOL), LDAP and the desk phone files
  never write (403 "Only your own contacts can be changed here"); company mode never writes.
- **New contacts** (`PUT` with `If-None-Match: *`, or a name not used yet) go into the address book they are put in
  (201); the program's file name for the card stays its name. **Changes** need `If-Match` with the card's ETag (428
  without, 412 if the card changed meanwhile: the program loads it again). A program that changed a contact the app or
  the web changed meanwhile: the proxy fetches the current one and applies the program's change on top, field by field;
  where both changed the same field the other change stays and the program's value goes into the note ("Changed on
  <this computer or the device> through the local proxy at <time>"). Fields a vCard cannot show (links, the other
  address books) stay as they are. **Moving** a contact to another address book is a delete and a new contact (CardDAV
  has no move); deleting a contact that is in several address books only takes it out of that one.
- **Photos** in a card are stored as the app stores them (at most 720×720, JPEG, no metadata; at most 2 MiB, else 413;
  JPEG, PNG, GIF, BMP, else 415). A card without a photo removes the contact's photo.
- **Deleting** puts the contact into the trash of the app and the web for 30 days, where it shows who deleted it (the
  key's name). The server lets one proxy key delete at most **200 own contacts a day** (UTC; then 403 "This proxy key
  has deleted 200 contacts today", nothing deleted), and the app and the web show a notice when a proxy key deleted
  contacts. A stolen key cannot remove photos it did not upload or touch anything but own contacts.
- **No offline queue.** While the server cannot be reached a write answers 503 with `Retry-After: 60` and the program
  tries again later; the local copy changes only after the server took a write.

## Desk phones

The contacts with phone numbers as the phones' own directory formats (as our server's), read-only, with a device
password (or the local password on this computer). All chosen address books (every contact once), or one:

| | |
|---|---|
| Yealink (remote phonebook) | `/dav/phonebook/yealink.xml` |
| Snom (directory) | `/dav/phonebook/snom.xml` |
| Grandstream (phonebook XML) | `/dav/phonebook/grandstream.xml`; the phone asks for `<path>/phonebook.xml`, so give it `/dav/phonebook/grandstream` |
| one address book | `/dav/phonebook/<book id>/yealink.xml` … (the id from the CardDAV address) |
| Fritz!Box | uses CardDAV: `https://<this computer>:8443/dav/` |

E.g. `https://monster:<device password>@192.168.1.10:8443/dav/phonebook/yealink.xml` (many phones can only do plain
HTTP: then switch plain HTTP on in LAN mode).

## Company mode

With a company API key (`mcm_…`, company portal → API keys) instead of a proxy key, the proxy does what the Docker
bridge of [monster-business](https://github.com/gongsearch/monster-business) does, with the library's own code, and
serves the customers over CardDAV and LDAP besides. The key decides the mode (paste it on the status page, `set-key`,
or `MONSTER_API_KEY`); one state folder per instance, in one mode.

- **The bridge's endpoints, unchanged**, on `127.0.0.1:8080` (`--bridge-port N`, 0 = off): `POST /pull`,
  `GET /customers`, `/removed?after=n`, `/withdrawn?after=n`, `/usage`, `/health`, with
  `Authorization: Bearer <MONSTER_BRIDGE_TOKEN>` (at least 32 characters; without it the proxy makes one and shows it
  on the status page). The state folder holds what the bridge's volume holds (`removed.jsonl`, `withdrawn.jsonl`,
  `list-marks.json`, `withdrawn-state.json`): every pull, the proxy's own or a caller's, writes removals and withdrawn
  values into their logs before they are confirmed. The bridge speaks plain HTTP, so it stays on 127.0.0.1 whatever
  `--listen` says; put a reverse proxy with TLS in front of it, or name another address yourself with
  `--bridge-listen ADDRESS` / `MONSTER_BRIDGE_LISTEN` (then the token and the customers' data cross that network
  unencrypted; the proxy warns at start). In a container (`MONSTER_PROXY_CONTAINER=1`) it follows
  `MONSTER_PROXY_LISTEN` as before, the port published on the host's 127.0.0.1.
- **Customers over CardDAV and LDAP** (a switch on the status page, default on): the address book "Customers"
  (`/dav/books/customers/`, `ou=customers,ou=books,dc=mycontact,dc=monster`), optionally one per data request
  (`dr-<request id>`). Only the fields each customer gave for the request, at their current state. A customer who stops
  sharing, or a value they withdraw, is gone at the next pull; CardDAV clients that sync are told so (sync-collection).
- **Pulls** at start, every 15 minutes (`--pull-minutes N` or the status page; 5 minutes to 7 days, the business terms
  ask for one at least every 7 days), with "Pull now", with `POST /pull`, and on the portal's **webhook**: set its URL
  to `<bridge>/webhook` (reached through your reverse proxy) and its secret as `MONSTER_WEBHOOK_SECRET` or on the
  status page; calls are checked as PROTOCOL.md §9 says (signature, at most 10 minutes old). Each pull is metered as
  the library's.
- **Errors** (key revoked, credit used up, server not reachable) show on the status page. A **revoked key** (401
  invalid_key, also when the company is no longer registered) deletes the copy at once: CardDAV and LDAP serve nothing,
  and the bridge's `GET /customers` no longer answers with the last pull. Otherwise (credit used up, server not
  reachable) the last state is served for at most **7 days** after the last pull that worked (the business terms ask
  for a pull at least every 7 days, and removed or withdrawn data must go): the page shows the copy's age and the day
  it goes; then the copy is deleted and nothing is served until a pull works. A customer whose data cannot be read
  right now keeps their last state with only the fields still asked, for at most 30 days. The copy is sealed
  (`company-copy.sealed`) with a key derived from the API key. A webhook call is taken once (a replay of the same
  signed call is refused, also after a restart: `webhook-seen.json`).

From the bridge image: stop it, copy its volume into the proxy's state folder (or mount it as `/data`), and start the
proxy with the same env file (`MONSTER_API_KEY`, `MONSTER_BRIDGE_TOKEN`, `MONSTER_URL`):

    docker run -d --name monster-proxy --network host -v monster-bridge:/data --env-file monster-bridge.env monster-proxy:0.8.0

Your systems keep calling the same endpoints with the same token. (Both images run as the user `monster` and keep
the volume at mode 700. Without host networking: `-e MONSTER_PROXY_LISTEN=0.0.0.0 -p 127.0.0.1:8080:8080
-p 127.0.0.1:8380:8380 -p 127.0.0.1:3890:3890`.)

## Security

- **Keys.** The proxy key is kept as a plain file (`proxy-key`, 0600) in the state folder, next to the sealed copy,
  until OS keychains come: whoever reads the state folder (a backup of it, another account with root) can open the
  copy and read your contacts with the key. Keep backups of the state folder as private as the key, or leave the
  folder out of them (a new key and a fresh sync restore everything). It derives
  `auth = HMAC(secret, "monster-pkey:auth")` (sent at login) and `wrap = HMAC(secret, "monster-pkey:wrap")` (opens your
  account key locally); the secret itself never leaves this machine.
- **Local copy.** `copy.sealed` holds the last sync, sealed (AES-GCM, as the rest of mycontact.monster) with
  `HMAC(secret, "monster-pkey:local")`. It is served while the server cannot be reached, for at most **30 days** after
  the last sync that worked (a contact who stops sharing must not stay readable here for ever; 30 days bridge holidays
  and long outages, and match the business terms' deletion period); the status page shows its age and, after a day,
  the day it goes. Then it is deleted and nothing is served until a sync works. A **revoked key** deletes it at once.
  A contact that cannot be read right now keeps its last state for at most 30 days. Removed contacts' ids leave the
  sync-collection records (tombstones) after 30 days. "Forget the key" on the status page deletes the key, the copy,
  the learnt keys, the rollback marks, the chosen address books and the local password (a new one is made).
- **State folder.** At start an existing state folder must belong to your user and must not be writable by others
  (else the proxy refuses to start); if it was readable by others it is made 0700 and a warning is printed.
  On Windows (no such permissions) the folder gets an access list for your user only, inherited by what is made in
  it, and the files already there get the same; if others had access before, a warning says so. This matters for a
  folder outside your profile (`--state C:\monster-proxy`); the default folder inside the profile is private anyway.
  **Not yet tested on Windows:** check once with `icacls <folder>` that only your user is listed, and keep the folder
  inside your profile if in doubt.
- **Who gets in from where.** Device passwords from other machines count only while LAN mode is on, and on the plain
  ports only while those are switched on for the LAN, whatever name the client calls the proxy by. A request too
  large to read counts as a login attempt like any other. `/health` says only that the proxy runs; the version is on
  the status page (and in LDAP's root entry after a bind). LDAP messages are at most 8 KiB and filters at most 32
  levels deep.
- **Checks as in the app.** The decryption, signature and key-pin checks are the app's own code. Pins the account's
  list does not have yet are kept by the proxy, so a key the server swaps later is refused; so are the mailboxes it
  once saw with an owner-signed key (an unsigned "converted" key is refused for them from then on; the app records
  this in the list, which a read-only key cannot write). Both are kept in `trust.sealed`, apart from the copy; if that
  file does not open, syncing stops (fails closed) and the page says so, until you forget the key and set it again. A
  damaged copy is made anew (the page says so). The rollback mark of the connection list (`list-marks.json`) refuses
  an older list than the proxy has seen.
- **Local access.** Without LAN mode everything listens on 127.0.0.1 and needs a password (other users of the
  computer reach 127.0.0.1 too): the local password to read (and to change own contacts if switched on), the admin
  password for the status page. Requests must name this computer in the Host header (127.0.0.1, localhost; in LAN mode
  also its LAN addresses and names and the names set on the status page; against DNS rebinding), and the status page's
  forms carry a token and are refused from other origins (CSRF); messages on the page come from the proxy only. Failed
  logins are limited per client address (20 a minute; IPv6 per /64), HTTP and LDAP together, except from this
  computer (other users there cannot lock you out; the passwords are random, about 115 bits).
- **Writing.** Only with a key of scope "own" (the server enforces it: own contacts and photos, never the connection
  list with its key pins) and only for passwords switched on (see [Writing own contacts](#writing-own-contacts)).
  Nothing is signed: the proxy still holds no signing key. A request body is read up to 1 MB, a `PUT` of a card up to
  4 MB once its password checked out.
- **Connections.** A request's headers and body must arrive within 10 seconds; at most 16 requests at a time per
  client address (64 from this computer) and 400 connections in all. LDAP: 16 connections per address (64 from this
  computer); one that does not bind within 10 seconds is closed, a bound one after 10 idle minutes. Answers of the
  server are read up to 64 MiB (a photo up to its maximum).
- **LAN.** The status page and the local password only from this computer; LAN clients with their own device
  passwords, over HTTPS/LDAPS unless plain is switched on (see [LAN mode](#lan-mode)).

## Build from source

In the app repository: `sh ./gradlew :monster-proxy:test :monster-proxy:fatJar`
(`monster-proxy/build/libs/monster-proxy-0.8.0-all.jar`). In the public repository: `./gradlew build`.

The proxy is built on the company library [monster-business](https://github.com/gongsearch/monster-business)
(the app's shared e2e code, the rollback marks) plus the app's own-contact files (`e2e/Own.kt`, `e2e/Vcard.kt`,
`sync/OwnMerge.kt`). CardDAV, LDAP and the vCard rendering are ported from the server's `CardDav.java`, `Ldap.java`
and `VCards.java`.
