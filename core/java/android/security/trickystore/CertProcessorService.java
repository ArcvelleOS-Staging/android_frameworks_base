/*
 * Copyright (C) 2026 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.security.trickystore;

import android.app.ActivityThread;
import android.content.pm.IPackageManager;
import android.hardware.security.keymint.EcCurve;
import android.hardware.security.keymint.KeyParameter;
import android.hardware.security.keymint.Tag;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.os.ServiceManager;
import android.security.keymaster.KeymasterDefs;
import android.security.pif.PlayIntegritySpoofService;
import android.security.postprocessor.CertificateChain;
import android.security.postprocessor.IKeystoreCertificatePostProcessor;
import android.security.postprocessor.KeyMaterial;
import android.util.Log;

import com.android.internal.org.bouncycastle.asn1.ASN1Encodable;
import com.android.internal.org.bouncycastle.asn1.ASN1OctetString;
import com.android.internal.org.bouncycastle.asn1.ASN1Sequence;
import com.android.internal.org.bouncycastle.asn1.ASN1Set;
import com.android.internal.org.bouncycastle.asn1.ASN1TaggedObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

import javax.security.auth.x500.X500Principal;

/**
 * system_server-side attestation post-processor. The keybox never leaves system_server.
 *
 * @hide
 */
public final class CertProcessorService extends IKeystoreCertificatePostProcessor.Stub {
    private static final String TAG = "CertProcessorService";
    private static final int TAG_ATTESTATION_APPLICATION_ID = 709;
    private static final int MAX_ATTESTATION_CHALLENGE_SIZE_BYTES = 128;

    static final String SERVICE_NAME = "trickystore_cert_processor.service";

    private static volatile CertProcessorService sInstance;

    public static void register() {
        if (Process.myUid() != Process.SYSTEM_UID) {
            return;
        }
        try {
            CertProcessorService service = sInstance;
            if (service == null) {
                service = new CertProcessorService();
                sInstance = service;
            }
            ServiceManager.addService(SERVICE_NAME, service);
            Log.i(TAG, "Registered " + SERVICE_NAME);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to register " + SERVICE_NAME, t);
        }
    }

    /** The processor binder for {@code uid}, or null if it has no use for it. */
    public static IBinder getForCaller(int uid) {
        final CertProcessorService service = sInstance;
        if (service == null) return null;
        final long token = Binder.clearCallingIdentity();
        try {
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (!ts.hasKeyboxes()) return null;
            return ts.isAttestationTarget(uid, packagesForUid(uid)) ? service : null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Only keystore2 may act for another UID; everyone else acts for themselves. */
    private static int resolveCallerUid(int claimedUid) {
        final int uid = Binder.getCallingUid();
        return uid == Process.KEYSTORE_UID ? claimedUid : uid;
    }

    @Override
    public CertificateChain processKeystoreCertificates(CertificateChain in, int callerUid) {
        final int uid = resolveCallerUid(callerUid);
        final long token = Binder.clearCallingIdentity();
        try {
            return processCertificates(in, uid);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static CertificateChain processCertificates(CertificateChain in, int callerUid) {
        if (in == null || in.leafCertificate == null || in.leafCertificate.length == 0) {
            return in;
        }
        try {
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (!ts.hasKeyboxes()) return in;

            final String[] own = packagesForUid(callerUid);
            if (own == null) {
                return in;
            }

            final CertificateFactory factory = CertificateFactory.getInstance("X.509");
            final X509Certificate leaf = (X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(in.leafCertificate));
            final String[] fromLeaf = packagesFromLeaf(leaf);
            // An app may only have its own attested certificates re-signed.
            if (fromLeaf != null && !Arrays.asList(own).containsAll(Arrays.asList(fromLeaf))) {
                return in;
            }
            final String[] packages = fromLeaf != null ? fromLeaf : own;
            if (!ts.isAttestationTarget(callerUid, packages)) {
                return in;
            }

            final Collection<? extends Certificate> rest = (in.remainingChain == null
                    || in.remainingChain.length == 0)
                    ? Collections.emptyList()
                    : factory.generateCertificates(new ByteArrayInputStream(in.remainingChain));

            final List<Certificate> chain = new ArrayList<>(rest.size() + 1);
            chain.add(leaf);
            chain.addAll(rest);
            final Certificate[] original = chain.toArray(new Certificate[0]);

            final Certificate[] hacked = CertificateHacker.hackCertificateChain(original, packages);
            if (hacked == null || hacked == original || hacked.length == 0) {
                return in;
            }

            final CertificateChain out = new CertificateChain();
            out.leafCertificate = hacked[0].getEncoded();
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (int i = 1; i < hacked.length; i++) {
                baos.write(hacked[i].getEncoded());
            }
            out.remainingChain = baos.toByteArray();
            Log.i(TAG, "Re-signed attestation leaf with keybox (" + hacked.length
                    + " certificates)");
            return out;
        } catch (CertificateException | IOException e) {
            Log.w(TAG, "Failed to post-process certificate chain: " + e);
            return in;
        }
    }

    @Override
    public KeyMaterial generateSoftwareAttestation(
            KeyParameter[] params, int securityLevel, int callerUid) {
        final int uid = resolveCallerUid(callerUid);
        final long token = Binder.clearCallingIdentity();
        try {
            return generateAttestation(params, securityLevel, uid);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static KeyMaterial generateAttestation(
            KeyParameter[] params, int securityLevel, int callerUid) {
        final TrickyStoreService ts = TrickyStoreService.getInstance();
        if (!ts.hasKeyboxes()) {
            throw new IllegalStateException("No keybox loaded");
        }
        final String[] packages = packagesForUid(callerUid);
        if (!ts.isAttestationTarget(callerUid, packages)) {
            throw new IllegalStateException("UID " + callerUid + " is not an attestation target");
        }
        final boolean pifTarget = isPifAttestationTarget(packages);
        Map<String, String> pifFields = Collections.emptyMap();
        if (pifTarget) {
            try {
                PlayIntegritySpoofService pif = PlayIntegritySpoofService.getInstance();
                if (pif.isSpoofBuildEnabled()) {
                    pifFields = pif.getBuildFields();
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to read PIF build fields for software attestation", e);
            }
        }

        final CertificateGenerator.KeyGenParameters kpParams =
                new CertificateGenerator.KeyGenParameters();
        kpParams.packages = packages;
        for (KeyParameter p : params) {
            int tag = p.tag;
            if (tag == Tag.ALGORITHM) {
                kpParams.algorithm = p.value.getAlgorithm();
            } else if (tag == Tag.KEY_SIZE) {
                kpParams.keySize = p.value.getInteger();
            } else if (tag == Tag.EC_CURVE) {
                kpParams.ecCurve = p.value.getEcCurve();
                kpParams.ecCurveName = ecCurveToName(kpParams.ecCurve);
            } else if (tag == Tag.PURPOSE) {
                kpParams.purpose.add(p.value.getKeyPurpose());
            } else if (tag == Tag.DIGEST) {
                kpParams.digest.add(p.value.getDigest());
            } else if (tag == Tag.PADDING) {
                kpParams.padding.add(p.value.getPaddingMode());
            } else if (tag == Tag.ATTESTATION_CHALLENGE) {
                byte[] challenge = p.value.getBlob();
                if (challenge != null && challenge.length > MAX_ATTESTATION_CHALLENGE_SIZE_BYTES) {
                    throw new IllegalArgumentException("Attestation challenge too large");
                }
                kpParams.attestationChallenge = challenge;
            } else if (tag == Tag.RSA_PUBLIC_EXPONENT) {
                kpParams.rsaPublicExponent = BigInteger.valueOf(p.value.getLongInteger());
            } else if (tag == Tag.RSA_OAEP_MGF_DIGEST) {
                kpParams.rsaOaepMgfDigest.add(p.value.getDigest());
            } else if (tag == Tag.CERTIFICATE_SERIAL) {
                kpParams.certificateSerial = new BigInteger(1, p.value.getBlob());
            } else if (tag == Tag.CERTIFICATE_NOT_BEFORE) {
                kpParams.certificateNotBefore = new Date(p.value.getDateTime());
            } else if (tag == Tag.CERTIFICATE_NOT_AFTER) {
                kpParams.certificateNotAfter = new Date(p.value.getDateTime());
            } else if (tag == Tag.CERTIFICATE_SUBJECT) {
                kpParams.certificateSubject = new X500Principal(p.value.getBlob());
            } else if (tag == Tag.ATTESTATION_APPLICATION_ID) {
                kpParams.attestationApplicationId = p.value.getBlob();
            } else if (tag == Tag.ATTESTATION_ID_BRAND) {
                kpParams.brand = identityBytes(pifFields.get("BRAND"),
                        Build.BRAND_FOR_ATTESTATION, Build.BRAND);
            } else if (tag == Tag.ATTESTATION_ID_DEVICE) {
                kpParams.device = identityBytes(pifFields.get("DEVICE"),
                        Build.DEVICE_FOR_ATTESTATION, Build.DEVICE);
            } else if (tag == Tag.ATTESTATION_ID_PRODUCT) {
                kpParams.product = identityBytes(pifFields.get("PRODUCT"),
                        Build.PRODUCT_FOR_ATTESTATION, Build.PRODUCT);
            } else if (tag == Tag.ATTESTATION_ID_MANUFACTURER) {
                kpParams.manufacturer = identityBytes(pifFields.get("MANUFACTURER"),
                        Build.MANUFACTURER_FOR_ATTESTATION, Build.MANUFACTURER);
            } else if (tag == Tag.ATTESTATION_ID_MODEL) {
                kpParams.model = identityBytes(pifFields.get("MODEL"),
                        Build.MODEL_FOR_ATTESTATION, Build.MODEL);
            } else {
                kpParams.addUserAuthParameter(p);
            }
        }

        if (kpParams.algorithm == 0) {
            kpParams.algorithm = KeymasterDefs.KM_ALGORITHM_EC;
        }
        if (kpParams.keySize == 0) {
            kpParams.keySize = kpParams.algorithm == KeymasterDefs.KM_ALGORITHM_RSA ? 2048 : 256;
        }
        if (kpParams.certificateSubject == null) {
            kpParams.certificateSubject = new X500Principal("CN=Android Keystore Key");
        }
        if (kpParams.certificateSerial == null) {
            kpParams.certificateSerial = new BigInteger(63, new SecureRandom()).setBit(0);
        }
        if (kpParams.certificateNotBefore == null) {
            kpParams.certificateNotBefore = new Date();
        }
        if (kpParams.certificateNotAfter == null) {
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.YEAR, 1);
            kpParams.certificateNotAfter = cal.getTime();
        }

        byte[] keyBytes = null;
        try {
            final KeyPair kp = CertificateGenerator.generateKeyPair(kpParams);
            if (kp == null) {
                throw new IllegalStateException("Failed to generate software key pair");
            }
            final List<Certificate> chain = CertificateGenerator.generateCertificateChain(
                    kp, kpParams, securityLevel, callerUid);
            if (chain == null || chain.isEmpty()) {
                throw new IllegalStateException("Failed to generate software certificate chain");
            }

            keyBytes = kp.getPrivate().getEncoded();
            if (keyBytes == null) {
                throw new IllegalStateException("Failed to encode software private key");
            }
            final KeyMaterial out = new KeyMaterial();
            out.keyData = keyBytes.clone();
            out.certificate = chain.get(0).getEncoded();
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (int i = 1; i < chain.size(); i++) {
                baos.write(chain.get(i).getEncoded());
            }
            out.certificateChain = baos.toByteArray();
            Log.i(TAG, "Generated software attestation (" + chain.size() + " certificates)");
            return out;
        } catch (IOException | CertificateException e) {
            throw new IllegalStateException("Failed to encode software certificate", e);
        } finally {
            if (keyBytes != null) {
                Arrays.fill(keyBytes, (byte) 0);
            }
        }
    }

    private static boolean isPifAttestationTarget(String[] packages) {
        if (packages == null) return false;
        for (String pkg : packages) {
            if ("com.google.android.gms".equals(pkg) || "com.android.vending".equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] identityBytes(String spoofed, String forAttestation, String fallback) {
        String value = (spoofed != null && !spoofed.isEmpty()) ? spoofed : null;
        if (value == null) {
            value = (forAttestation == null || forAttestation.isEmpty()
                    || "unknown".equalsIgnoreCase(forAttestation)) ? fallback : forAttestation;
        }
        return (value == null || value.isEmpty())
                ? null : value.getBytes(StandardCharsets.UTF_8);
    }

    private static String ecCurveToName(int curve) {
        switch (curve) {
            case EcCurve.P_224: return "secp224r1";
            case EcCurve.P_256: return "secp256r1";
            case EcCurve.P_384: return "secp384r1";
            case EcCurve.P_521: return "secp521r1";
            default: return "secp256r1";
        }
    }

    private static String[] packagesForUid(int uid) {
        try {
            IPackageManager pm = ActivityThread.getPackageManager();
            return pm == null ? null : pm.getPackagesForUid(uid);
        } catch (Exception e) {
            return null;
        }
    }

    private static String[] packagesFromLeaf(X509Certificate leaf) {
        try {
            byte[] extValue = leaf.getExtensionValue(CertificateGenerator.ATTESTATION_OID.getId());
            if (extValue == null) return null;
            ASN1OctetString outer = ASN1OctetString.getInstance(extValue);
            ASN1Sequence keyDesc = ASN1Sequence.getInstance(outer.getOctets());
            if (keyDesc.size() < 7) return null;
            String[] result = extractAppIdFromSequence(
                    ASN1Sequence.getInstance(keyDesc.getObjectAt(6)));
            if (result != null) return result;
            if (keyDesc.size() >= 8) {
                return extractAppIdFromSequence(ASN1Sequence.getInstance(keyDesc.getObjectAt(7)));
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to read attested application ID", e);
        }
        return null;
    }

    private static String[] extractAppIdFromSequence(ASN1Sequence seq) {
        for (ASN1Encodable entry : seq) {
            ASN1TaggedObject tagged = ASN1TaggedObject.getInstance(entry);
            if (tagged.getTagNo() == TAG_ATTESTATION_APPLICATION_ID) {
                ASN1OctetString appIdBytes = ASN1OctetString.getInstance(tagged.getBaseObject());
                ASN1Sequence appId = ASN1Sequence.getInstance(appIdBytes.getOctets());
                ASN1Set pkgInfos = ASN1Set.getInstance(appId.getObjectAt(0));
                String[] result = new String[pkgInfos.size()];
                for (int i = 0; i < pkgInfos.size(); i++) {
                    ASN1Sequence info = ASN1Sequence.getInstance(pkgInfos.getObjectAt(i));
                    ASN1OctetString nameBytes = ASN1OctetString.getInstance(info.getObjectAt(0));
                    result[i] = new String(nameBytes.getOctets(), StandardCharsets.UTF_8);
                }
                return result;
            }
        }
        return null;
    }
}
