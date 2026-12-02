Throw-away self-signed EC certificate and key (CN=transactions-service, 100 years) used only by
FraudMtlsProfileTest to load the `mtls` Spring profile's SSL bundle. test-ca.crt is a copy of the
certificate so the bundle's truststore has something to load. Not a secret; never used outside tests.
