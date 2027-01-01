# Drivers README 

Each cloud has its own module, so a project can take only the SDKs it needs:

| Module | Artifact | Reads |
|---|---|---|
| `drivers:s3` | `gor-drivers-s3` | `s3:`, and the shared `s3data:`, `s3datafile:`, `s3region:`, `s3regionfile:`, `s3global:` and `s3globalfile:` |
| `drivers:oci` | `gor-drivers-oci` | `oci:`, `oc:`, and the `https:` addresses of OCI object storage |
| `drivers:gcs` | `gor-drivers-gcs` | `gs:` |
| `drivers:azure` | `gor-drivers-azure` | `az:` |

`gor-drivers` has no code of its own and brings all four. Drivers are found at runtime, so having the module on the
classpath is enough.

`gor-gortools` and `gor-gorscripts` bring `gor-drivers`, so GOR reads from every cloud by default. To get only some,
leave it out and add the ones you need:

```groovy
implementation('org.gorpipe:gor-gortools:<version>') { exclude group: 'org.gorpipe', module: 'gor-drivers' }
runtimeOnly 'org.gorpipe:gor-drivers-s3:<version>'
```

Without `gor-drivers-oci`, the plain HTTP driver reads the `https:` addresses of OCI object storage. That works for
public objects, and fails with an HTTP error for the rest.

## Setup

For the driver tests to run several secrets need to be set.  The secrets are stored in [Secret Server](https://secretserver.wuxinextcode.com/SecretServer/SecretView.aspx?secretid=4153)

The content can either be copied to `tests/config/secrets.env` file or used to set the necessary environment variables.
         
Tests that access the cloud should be marked as IntegrationTest.
      
### Access variables for S3 testing
#### Three keys sets for AWS S3.
```
S3_KEY
S3_SECRET
```
                                  
#### Access keys for S3 compatiple storage at Google cloud.
```
S3_GOOGLE_KEY
S3_GOOGLE_SECRET
```
  
### Access variables for Google Cloud
```
GS_CLIENT_ID
GS_SECRET
GS_REFRESH_TOKEN
```

### Access variables for OCI S3 compatibility
```
S3_COMPAT_KEY
S3_COMPAT_SECRET
S3_COMPAT_ENDPOINT
```

### Access variables for OCI
```
OCI_TENANT
OCI_USER

OCI_AUTH_TOKEN_KEY_FILE
OCI_AUTH_TOKEN_KEY
OCI_AUTH_TOKEN_JWT

OCI_SIMPLE_PRIVATE_KEY
OCI_SIMPLE_FINGERPRINT
```

### secrets.env File
The tests read config from the  `tests/config/secrets.env` if it exists.
