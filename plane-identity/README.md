# Identity plane

Identity establishes who is calling and what they can access. It also provides the APIs for secrets, cryptography, conversation encryption, and device-backed app unlock.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-auth-core` | Models principals and permissions and evaluates access rules. | public | experimental |
| `reaktor-auth-contract` | Declares the sign-in service and its request and response types, with no UI. | public | experimental |
| `reaktor-auth` | Turns external provider sign-ins into Reaktor principals and sessions. | public | experimental |
| `reaktor-secrets` | Defines secret references and store adapters for retrieving them. | public | experimental |
| `reaktor-security` | Encrypts conversations and manages group membership with Messaging Layer Security (MLS). | public | experimental |
| `reaktor-unlock` | Locks app content and uses device authentication to unlock it. | public | experimental |

## Allowed dependencies

- May use Origin and Data.
- May be used by Work, Cloud, Platform, and Agentic.

## Start reading

- [Authentication overview](reaktor-auth/README.md)
- [Conversation encryption overview](reaktor-security/README.md)

## Formal verification

Identity splits cleanly between **Tier A** security kernels (`reaktor-auth-core`, `reaktor-security`) and **Tier C** provider/platform wrappers. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-auth-core` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-auth-core/formal/README.md) |
| `reaktor-security` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-security/formal/README.md) |
| `reaktor-auth`, `reaktor-secrets`, `reaktor-unlock` | **C** | none | excluded | Thin provider/OS wrappers; do not add `formal/` directories |
