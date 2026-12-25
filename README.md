# mcp-homebase

Run your own MCP servers at home and use them from Claude everywhere: web,
phone, desktop and scheduled tasks. One small Clojure service, one owner, one
address, as many connectors as you like.

It comes with a **mail connector** for iCloud or any other IMAP mailbox. Claude
can search, read, mark, move, junk and trash mail. It cannot send any, and it
cannot delete anything permanently.

```
 Claude (web, phone, desktop, tasks)
        |
 Anthropic's servers
        |  HTTPS
        v
 your proxy (Caddy, nginx, ...)
        |  localhost
        v
 mcp-homebase
        +-- /mail/mcp    -> your mailbox
        +-- /<yours>/mcp -> whatever you build next
```

It runs happily on old hardware: it was built for a 2008 Core 2 Duo, where it
uses about 100 MB of memory.

## Install

You need Debian 12+ or Ubuntu 22.04+ on x86-64, a hostname that points to your
server, and an HTTPS proxy. Java comes with the installer, apart from any Java
you already have.

1. Get the latest release and check it:

   ```
   V=$(curl -fsSL https://api.github.com/repos/jmshelby/mcp-homebase/releases/latest | sed -nE 's/.*"tag_name": "v([^"]+)".*/\1/p')
   curl -fsSLO "https://github.com/jmshelby/mcp-homebase/releases/download/v$V/mcp-homebase-$V.tar.gz{,.sha256}"
   sha256sum -c "mcp-homebase-$V.tar.gz.sha256"
   tar xzf "mcp-homebase-$V.tar.gz"
   ```

2. Install, then fill in the settings:

   ```
   sudo "./mcp-homebase-$V/deploy/install.sh"
   sudo cp /etc/mcp-homebase/config.example.edn /etc/mcp-homebase/config.edn
   sudo nano /etc/mcp-homebase/config.edn
   ```

3. Add the secrets. Nothing is shown as you type. For iCloud, use an
   app-specific password from [account.apple.com](https://account.apple.com),
   not your Apple password.

   ```
   sudo homebase set-passphrase
   sudo homebase set-secret mail-password
   sudo homebase start
   ```

4. Point your proxy at `127.0.0.1:8420`.
   [deploy/proxy/Caddyfile.example](deploy/proxy/Caddyfile.example) shows how,
   and how to let in only your home and Anthropic. Then run
   `sudo homebase doctor`, which checks everything and says what to fix.

5. In Claude, add a custom connector with the address
   `https://<your hostname>/mail/mcp`, and enter your passphrase when asked.

## Running it

| Command | What it does |
|---|---|
| `homebase status` | What is running, and whether each connector works |
| `homebase logs` | Follow the log |
| `homebase doctor` | Check everything and say what to fix |
| `homebase start`, `stop`, `restart` | Control the service |
| `homebase set-secret NAME` | Change a secret |
| `homebase set-passphrase` | Change the sign-in passphrase |
| `homebase revoke-all` | Sign every app out |
| `homebase rollback` | Go back to the version before this one |

Most of them need `sudo`. The service starts at boot, and comes back by itself
after a crash or a hang. To upgrade, run a newer release's `install.sh`. If the
new version does not start, the old one is put back.

## Mail tools

| Tool | What it does |
|---|---|
| `list_folders` | Folders with message and unread counts |
| `search_messages` | Filter by folder, read state, sender, subject, text and date |
| `read_message` | Plain text and attachment names. Never marks as read |
| `mark_messages` | Read or unread |
| `move_messages` | To any folder |
| `mark_junk`, `not_junk` | To junk, or back to the inbox |
| `delete_messages` | To the trash |

Attachments are listed but not opened.

## Security

- **Sign-in:** OAuth 2.1 with PKCE and one passphrase, stored hashed. Wrong
  guesses are limited. Only Claude's callback address is accepted unless you
  add others.
- **Tokens:** last an hour, are stored hashed, and work for one connector only.
  Refresh tokens change on every use, and reusing an old one ends the
  connection.
- **The service:** has its own user with no privileges and a tight systemd
  sandbox. Secrets are readable by root only and handed over by systemd.
- **Logs:** tool names, counts and results. Never mail content.

Two things no code here can fix. The AI provider sees the mail it reads. And an
email can try to give the AI instructions: message text is labelled as
untrusted and hidden text is removed, but review what the AI does with your
mail, especially if other connectors can send things.

See [SECURITY.md](SECURITY.md) to report a problem.

## Build your own connector

A connector is one Clojure function that returns a name and some tools. See
[docs/writing-a-connector.md](docs/writing-a-connector.md).

## Development

```
clojure -M:test                               # tests, with a throwaway mail server
clojure -M:run config.edn                     # run it; secrets come from ./secrets
clojure -T:build uber :version '"1.2.3"'      # build target/homebase.jar
```

## License

[MIT](LICENSE)
