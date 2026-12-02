# ISO 20022 messaging and SFTP file exchange

`payments-service` can take payment instructions as ISO 20022 XML, send its clearing instruction as ISO 20022, and
reconcile from an ISO 20022 bank statement delivered over SFTP. The JSON API, the fixed-width clearing record and the
fixed-width settlement file keep working and stay the defaults.

| Message | Direction | Where | Default |
| --- | --- | --- | --- |
| `pain.001.001.09` customer credit transfer initiation | in, from the customer | `POST /api/v1/payments/iso20022/pain001` (`application/xml`) | always available |
| `pacs.008.001.08` FI to FI customer credit transfer | out, to clearing | MQ instruction message | off: `PAYMENTS_CLEARING_MESSAGE_FORMAT=pacs008` |
| `camt.053.001.08` bank to customer statement | in, from clearing | SFTP inbox, or built by the clearing simulator | off: `RECONCILIATION_SOURCE=camt053-sftp` |

The code is in `com.banking.payments.iso20022` (parsers, builders) and `com.banking.payments.sftp` (transport).
There is no JAXB: messages are read with a hardened DOM parser and written with StAX.

## Validation approach

The official ISO XSDs are not bundled. Each reader instead checks the namespace, the elements it needs, ISO patterns
(references, dates, amounts) and cross-field controls (counts, control sums, balances), and rejects anything outside
the profile below instead of guessing. Optional elements outside the profile (for example `RmtInf`) are ignored.
Output follows the XSD element order but is not validated against the official schema in this repository.

All XML goes through `SecureXml.parse`: DOCTYPE declarations are refused, which removes external entities,
external DTDs and entity-expansion bombs; secure processing is on, XInclude is off, input is size-limited, and the
parser fails closed if it cannot be configured safely. Error messages never echo document content. The tests include
a loopback HTTP server that proves a DOCTYPE pointing at it is never fetched.

## pain.001.001.09 intake

`POST /api/v1/payments/iso20022/pain001` with a bearer token and `Content-Type: application/xml`. Response `202`
carries one `{endToEndId, paymentId, status}` per credit transfer; an invalid message is `400`
`{"code":"INVALID_PAIN001","detail":"..."}`.

Mapping onto the existing payment model:

| pain.001 | Payment |
| --- | --- |
| `DbtrAcct/Id/Othr/Id` (digits) | `accountId` |
| `CdtrAcct/Id/Othr/Id` as `BSB-account`, e.g. `062000-123456` (hyphens optional) | `destination` = BSB + account (12 digits) |
| or `CdtrAcct/Id/Othr` with `SchmeNm/Prtry` = `CLEARING_DEST` and a 12-character id | `destination` verbatim |
| `Amt/InstdAmt` (AUD, max 2 decimals) | `amountMinor` |
| `GrpHdr/MsgId` + `PmtId/EndToEndId` | idempotency key `MsgId:EndToEndId` |

Rules: `PmtMtd` is `TRF`; at most 100 transfers and 1 MiB; `NbOfTxs` (required in `GrpHdr`) and any `CtrlSum` must
match; `MsgId` and `EndToEndId` match `[A-Za-z0-9._-]{1,35}` and `EndToEndId` is unique in the message; when
`CdtrAgt` carries a BSB it must equal the BSB in the account. The 12-character clearing destination is why BSB
accounts must have a 6-digit account number; other account numbers go through `CLEARING_DEST`. `ReqdExctnDt` is
validated but not used for scheduling: payments start immediately.

The whole message is one transaction, so it is accepted whole or not at all. Re-sending a message is safe (same
keys, same payments). Re-using `MsgId:EndToEndId` with different details is `409` and rolls the message back. The
operation is in `contracts/openapi/payments.yaml` (tag `iso20022`).

## pacs.008.001.08 on the MQ transport

Set `PAYMENTS_CLEARING_MESSAGE_FORMAT=pacs008` on `payments-worker` (Compose: `BANKING_PAYMENTS_CLEARING_MESSAGE_FORMAT`)
to send each instruction as an XML `TextMessage` with property `messageFormat=pacs.008.001.08` instead of the 66-byte
record. `PAYMENTS_ORIGINATOR_BSB` (default `062000`) fills `DbtrAgt`.

* Receivers (`MqClearingTransport.receive`, so the simulator and the worker) accept both formats by message type, so
  a rollout can be staged: upgrade receivers first, then switch the sender.
* Only the instruction changes. `ACCEPTED`/`SETTLED`/`REJECTED` replies, the settlement file and the backout queue
  are unchanged (the ISO counterpart would be `pacs.002`, not implemented).
* The 36-character payment id is the `UETR` (when it is a version 4 UUID, which generated ids are) and, as 32 hex
  digits, the `EndToEndId`/`InstrId`/`TxId`. The destination is carried verbatim in `CdtrAcct/Id/Othr/Id`; a
  12-digit destination is also split into a creditor-agent BSB (`ClrSysId/Cd` `AUBSB`). Names the instruction does
  not carry are `NOTPROVIDED`. Currency is `AUD`, settlement method `CLRG`.

## camt.053.001.08 reconciliation

`Reconciliation.runCamt053` reconciles a camt.053 statement exactly like the fixed-width settlement file: the same
per-record outcomes, `clearing_inbox` writes, `MISSING_RECORD` detection and late-discrepancy handling. The raw XML
is stored as the evidence and hashed; the same bytes for the same date are a no-op and different evidence for a
reconciled date fails with `Reconciliation.EvidenceChanged`. One evidence source per business date.

Profile: exactly one `Stmt`; its business date is the date of the closing booked balance (`Bal` `CLBD`) and
`ElctrncSeqNb` (default 1) is the sequence. A `BOOK` `DBIT` entry with an AUD amount, `AcctSvcrRef` (12-character
clearing reference) and `NtryDtls/TxDtls/Refs/EndToEndId` (payment id, 32 hex) is an outbound settlement. `CRDT` and
non-`BOOK` entries are ignored. A reversal, an unreadable reference, a balance that does not equal opening plus
entries (when `OPBD` and `CLBD` are both present) or a wrong `NbOfNtries` rejects the whole statement so an operator
looks at it. Flyway `V9` adds `reconciliation_run.source` (`SETTLEMENT_FILE` or `CAMT053`); the unique file sequence
now applies only to the fixed-width file, because a bank's sequence repeats across days.

`RECONCILIATION_SOURCE` selects the job's source: `settlement-file` (default, the S3 object per date) or
`camt053-sftp` (poll the SFTP inbox; needs `SFTP_ENABLED=true`). The job exits non-zero when a file failed to
process, so the CronJob retries.

## SFTP file exchange

Apache MINA SSHD client (`org.apache.sshd:sshd-sftp`); tests use an embedded MINA SSHD server.

Layout, relative to the SFTP user's home (the chroot with atmoz/sftp):

| Directory | Use |
| --- | --- |
| `inbox/` | the bank drops camt.053 statements; this service polls it |
| `outbox/` | this service uploads files |
| `settlement/` | fixed-width settlement files from the simulator (not polled) |
| `acks/` | `<file>.ack` written by the receiver of each file |
| `archive/yyyy-MM-dd/` | processed files and collected acknowledgements |
| `error/` | rejected files |

Behaviour:

* **Atomic upload**: bytes go to `name.part`, the size is checked, then it is renamed to `name`. Readers never see
  a final name that is being written. Listings ignore `.part`, `.tmp`, hidden files and names outside
  `[A-Za-z0-9][A-Za-z0-9._-]{0,199}`. A `.part` left by a crash is overwritten by the retry.
* **Partial files**: files younger than `SFTP_MIN_FILE_AGE` (default `PT5S`) are skipped. A file that is not yet a
  complete XML document is left in place; after `SFTP_INCOMPLETE_GRACE` (default `PT10M`) it is quarantined to
  `error/` with a rejecting acknowledgement and no ledger row, so a later complete copy under the same name still
  works. A DOCTYPE or any other invalid content is rejected at once.
* **Duplicates**: `payments.file_exchange` (and `clearing.file_exchange` for the simulator) has one row per
  `(direction, filename)` with the SHA-256. The same name and checksum is a duplicate (acknowledged, archived,
  not processed again); the same name with different content is a conflict (rejected, second acknowledgement name
  `<file>.<sha8>.ack`, original untouched). The ledger row and the business effect (reconciliation) commit in one
  transaction; the acknowledgement and archive move happen after the commit, so a crash in between is repaired by
  the next poll treating the file as a duplicate. A statement for a business date that has not closed is deferred.
* **Acknowledgements**: `STATUS=ACCEPTED|DUPLICATE|REJECTED`, `FILE`, `SHA256`, optional `DETAIL`, with no
  timestamps so a re-sent acknowledgement is byte-identical. `SftpOutboundSender` records `SENT`, then `ACKED` or
  `ACK_REJECTED` when the acknowledgement appears.
* **Wiring**: with `SFTP_ENABLED=true` the clearing simulator also delivers each closed business date as
  `camt053-<date>-<seq>.xml` into `inbox/` and `settlement-<date>-<seq>.dat` into `settlement/`
  (`SFTP_EXPORT_FORMATS`, default `camt053,settlement`; S3 stays the system of record) and collects
  acknowledgements; the reconciliation job polls `inbox/` when `RECONCILIATION_SOURCE=camt053-sftp`. Pacs.008
  messages are sent over MQ, not as SFTP files.

Settings (all environment variables): `SFTP_ENABLED`, `SFTP_HOST`, `SFTP_PORT` (22), `SFTP_USERNAME`,
`SFTP_PASSWORD`, `SFTP_HOST_KEY_SHA256` (`SHA256:...`), `SFTP_VERIFY_HOST_KEY` (true), `SFTP_MIN_FILE_AGE`,
`SFTP_INCOMPLETE_GRACE`, `SFTP_INBOX_DIR`, `SFTP_OUTBOX_DIR`, `SFTP_ACK_DIR`, `SFTP_ARCHIVE_DIR`, `SFTP_ERROR_DIR`,
`SFTP_SETTLEMENT_DIR`, `SFTP_STATEMENT_ACCOUNT`, `SFTP_EXPORT_FORMATS`. Password authentication only. The host key is
verified by fingerprint; with `SFTP_VERIFY_HOST_KEY=true` a missing fingerprint is a startup error, never "accept
anything". Find a fingerprint with `ssh-keyscan host | ssh-keygen -lf -`.

## Running it

Compose (Docker). The `sftp` service is behind the `sftp` profile, and it refuses to start without a password, so
nothing changes for a stack that does not use it:

```bash
export BANKING_SFTP_PASSWORD=...           # no ':'; also used by the clients
export BANKING_SFTP_ENABLED=true
export BANKING_RECONCILIATION_SOURCE=camt053-sftp
export COMPOSE_PROFILES=sftp
make up-all                                # default + mq + payments overlays, plus the sftp profile
# the reconciliation job is a one-shot (profile `reconciliation`); run it whenever statements may have arrived
docker compose -f docker-compose.yml -f docker-compose.mq.yml -f docker-compose.payments.yml \
  run --rm payments-reconciliation
```

Dev defaults skip host key verification (`BANKING_SFTP_VERIFY_HOST_KEY=false`) because the container makes a new key
on each start. `make up-all` and `make down-all` run the three Compose files together and only include the `sftp` service when
`COMPOSE_PROFILES` says so. Switch the instruction format with `BANKING_PAYMENTS_CLEARING_MESSAGE_FORMAT=pacs008`.

Kubernetes: `kubectl apply -k kubernetes/overlays/payments-sftp` after creating Secret `banking-payments-sftp`
(`SFTP_PASSWORD`). It layers an SFTP StatefulSet, a NetworkPolicy and the settings above over `payments-local`.

## Limits

* Password authentication only; no client keys. Host key by fingerprint.
* BSB accounts need 6-digit account numbers (12-character destination); no `pacs.002` replies; one statement per
  file; reversals are rejected, not processed.
* The simulator's statement balances are synthetic (opening 0, closing the total debited).
* Pacs.008 and camt.053 are not validated against the official XSDs.
