# Third-party parts of the DNS tunnel

- **Soar**, https://github.com/getlantern/soar: the tunnel itself. Apache License 2.0, Copyright Lantern.
- **KevinNet DNS**: resolvers in `data/ir.txt`, taken through Soar's own lists. MIT License, Copyright (c) 2026 Kevin Haji.
- **Unbar**, https://github.com/viahamed/unbar: further resolvers in `data/ir.txt`. GNU General Public License v3.0.
- `shared/dns-servers.txt` lists servers that the WhiteDNS channel published for everyone. They belong to their
  operators, who may switch them off at any time. None of WhiteDNS's code is used here.

Everything else in this folder is part of Freeport and under its licence.
