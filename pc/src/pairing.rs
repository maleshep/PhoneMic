//! The pairing token and the PC's key. Same files and format as the Python server,
//! so a phone that is already paired stays paired.

use std::path::Path;
use std::sync::Arc;

use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use ring::rand::{SecureRandom, SystemRandom};
use tokio_rustls::rustls::pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer};
use tokio_rustls::rustls::{crypto::ring as provider, ServerConfig};

pub struct Identity {
    pub token: String,
    /// SHA-256 of the public key, in hex. The phone app trusts only this key.
    pub fingerprint: String,
    pub tls: Arc<ServerConfig>,
}

pub fn load(folder: &Path) -> Result<Identity, String> {
    std::fs::create_dir_all(folder).map_err(|e| format!("Could not create {}: {e}", folder.display()))?;
    let token = load_token(&folder.join("token.txt"))?;
    let key = load_key(&folder.join("key.pem"))?;
    let fingerprint = hex(ring::digest::digest(&ring::digest::SHA256, &key.public_key_der()).as_ref());

    // The certificate is remade at each start; only the key has to stay the same.
    let mut params = CertificateParams::new(vec!["localhost".to_string()]).map_err(text)?;
    params.distinguished_name = DistinguishedName::new();
    params.distinguished_name.push(DnType::CommonName, "PhoneMic");
    let certificate = params.self_signed(&key).map_err(text)?;
    let private = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der()));
    let tls = ServerConfig::builder_with_provider(Arc::new(provider::default_provider()))
        .with_safe_default_protocol_versions()
        .map_err(text)?
        .with_no_client_auth()
        .with_single_cert(vec![certificate.der().clone()], private)
        .map_err(text)?;

    Ok(Identity { token, fingerprint, tls: Arc::new(tls) })
}

fn load_token(path: &Path) -> Result<String, String> {
    if let Ok(saved) = std::fs::read_to_string(path) {
        let saved = saved.trim();
        if saved.len() >= 16 {
            return Ok(saved.to_string());
        }
    }
    let mut bytes = [0u8; 18];
    SystemRandom::new().fill(&mut bytes).map_err(|_| "No random numbers available".to_string())?;
    let token = hex(&bytes);
    std::fs::write(path, &token).map_err(|e| format!("Could not save the pairing token: {e}"))?;
    Ok(token)
}

fn load_key(path: &Path) -> Result<KeyPair, String> {
    match std::fs::read_to_string(path) {
        // A key that exists but can't be read must not be silently replaced: that would unpair the phone.
        Ok(pem) => KeyPair::from_pem(&pem).map_err(|e| format!("Could not read {}: {e}", path.display())),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let key = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).map_err(text)?;
            std::fs::write(path, key.serialize_pem()).map_err(|e| format!("Could not save the key: {e}"))?;
            Ok(key)
        }
        Err(error) => Err(format!("Could not read {}: {error}", path.display())),
    }
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn text(error: impl std::fmt::Display) -> String {
    error.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_survives_a_restart() {
        let folder = std::env::temp_dir().join(format!("phonemic-test-{}", std::process::id()));
        let first = load(&folder).unwrap();
        let second = load(&folder).unwrap();
        assert_eq!(first.token, second.token);
        assert_eq!(first.fingerprint, second.fingerprint);
        assert_eq!(first.fingerprint.len(), 64);
        std::fs::remove_dir_all(folder).unwrap();
    }
}
