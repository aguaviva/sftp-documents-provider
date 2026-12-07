# SSH key format and conversion

The app requires only an **RSA private key in PEM format**. It derives the
public key during authentication. The private key must start with:

```text
-----BEGIN RSA PRIVATE KEY-----
```

Modern OpenSSH private keys usually start with
`-----BEGIN OPENSSH PRIVATE KEY-----`; that format is not accepted by this
app's current authentication path. Encrypted private keys are also not
accepted: the app supplies an empty passphrase when authenticating. The
matching public key must still be installed on the remote account in
`~/.ssh/authorized_keys`.

## Convert an existing RSA key

Run these commands on your computer, replacing `id_rsa` with your key's path:

```sh
cp ~/.ssh/id_rsa ~/.ssh/id_rsa.pem
ssh-keygen -p -m PEM -N "" -f ~/.ssh/id_rsa.pem
```

If prompted, enter the key's current passphrase. `-N ""` leaves the converted
key unencrypted, which this app requires. Keep the backup somewhere secure.

Check the output format:

```sh
head -n 1 ~/.ssh/id_rsa
```

It should print `-----BEGIN RSA PRIVATE KEY-----`. Derive the matching OpenSSH-format public key to install on the server:

## Create a compatible RSA key

If your existing key is not RSA, create a separate RSA key for this app:

```sh
ssh-keygen -t rsa -b 3072 -m PEM -N "" -f ~/.ssh/sftp_rsa
```

This creates `~/.ssh/sftp_rsa` (the private key) and
`~/.ssh/sftp_rsa.pub` (the public key). The app only needs the private key;
add the `.pub` key to the remote account's `~/.ssh/authorized_keys`.

## Add the key in the app

1. Open the key manager and choose **Add Keys**.
2. Enter a key name, for example `sftp_rsa`.
3. Paste the complete contents of `sftp_rsa` into the private-key field,
   including its `BEGIN` and `END` lines.
4. Save the key and select it in the connection settings.

The private key is secret. Do not send it to anyone or paste it into online
conversion services. Protect the unencrypted key file and its backup.

## Troubleshooting authentication

Use **Test Connection** in the app. It reports the libssh2 error code and
message, plus the authentication methods the server advertised when available.
This helps distinguish a key-loading or protocol problem from a rejected
public key. SSH servers may deliberately return only a generic authentication
failure, so the client cannot always identify the exact server-side reason.

For the authoritative reason, check the SSH server's authentication log while
testing:

```sh
sudo journalctl -f -u sshd
```

On Debian/Ubuntu the service may be named `ssh`; the message may also be in
`/var/log/auth.log` or `/var/log/secure`, depending on the server.

You can compare with OpenSSH from a computer using the same account, host, port,
and converted private key:

```sh
ssh -vvv -o IdentitiesOnly=yes -i ~/.ssh/id_rsa.pem -p 22 username@server
```

Replace `22`, `username`, and `server` with the connection's values. Keep the
private key out of logs and support messages.
