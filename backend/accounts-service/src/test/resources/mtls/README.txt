Throw-away EC test PKI (100 years) used only by LedgerMtlsTest and AccountsMtlsProfileTest.
test-ca signs server (accounts-service), transactions-client (CN transactions-service) and
intruder-client (CN intruder-service: a valid certificate that is not allowlisted).
rogue-client claims CN transactions-service but is signed by rogue-ca, which the server does
not trust. The CA private keys were discarded. Not secrets; never used outside tests.
