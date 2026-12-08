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
import android.hardware.security.keymint.KeyParameterValue;
import android.hardware.security.keymint.Tag;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.android.internal.org.bouncycastle.asn1.ASN1Encodable;
import com.android.internal.org.bouncycastle.asn1.ASN1OctetString;
import com.android.internal.org.bouncycastle.asn1.ASN1Sequence;
import com.android.internal.org.bouncycastle.asn1.ASN1Set;
import com.android.internal.org.bouncycastle.asn1.ASN1TaggedObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import javax.security.auth.x500.X500Principal;

/**
 * system_server-side attestation processor. The keybox never leaves system_server.
 *
 * @hide
 */
public final class CertProcessorService extends IAttestationProcessor.Stub {
    private static final String TAG = "CertProcessorService";
    private static final int TAG_ATTESTATION_APPLICATION_ID = 709;
    private static final int MAX_ATTESTATION_CHALLENGE_SIZE_BYTES = 128;

    private static volatile CertProcessorService sInstance;

    public static void register() {
        if (Process.myUid() != Process.SYSTEM_UID) {
            return;
        }
        if (sInstance == null) {
            sInstance = new CertProcessorService();
            Log.i(TAG, "CertProcessorService initialized");
        }
    }

    /** Returns the processor for {@code uid}, or null if not targeted or no keybox loaded. */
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

    @Override
    public int getAttestationMode() {
        final int uid = Binder.getCallingUid();
        final long token = Binder.clearCallingIdentity();
        try {
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (!ts.hasKeyboxes()) return AttestationClient.MODE_NONE;
            final String[] packages = packagesForUid(uid);
            if (ts.needGenerate(uid, packages)) return AttestationClient.MODE_GENERATE;
            if (ts.needHack(uid, packages)) return AttestationClient.MODE_LEAF_HACK;
            return AttestationClient.MODE_NONE;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override
    public void noteTeeBroken() {
        final int uid = Binder.getCallingUid();
        final long token = Binder.clearCallingIdentity();
        try {
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (ts.isAttestationTarget(uid, packagesForUid(uid))) {
                ts.noteTeeBroken();
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override
    public AttestationResult processCertificateChain(byte[] leafBytes, byte[] remainingBytes) {
        final int uid = Binder.getCallingUid();
        final long token = Binder.clearCallingIdentity();
        try {
            if (leafBytes == null || leafBytes.length == 0) return null;
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (!ts.hasKeyboxes()) return null;

            final CertificateFactory factory = CertificateFactory.getInstance("X.509");
            final X509Certificate leaf = (X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(leafBytes));
            final String[] fromLeaf = packagesFromLeaf(leaf);
            final String[] own = packagesForUid(uid);
            // An app may only have its own attested certificates re-signed.
            if (own == null) {
                return null;
            }
            if (fromLeaf != null && !Arrays.asList(own).containsAll(Arrays.asList(fromLeaf))) {
                return null;
            }
            final String[] packages = fromLeaf != null ? fromLeaf : own;
            if (!ts.isAttestationTarget(uid, packages)) {
                return null;
            }

            final List<Certificate> input = new ArrayList<>();
            input.add(leaf);
            if (remainingBytes != null && remainingBytes.length > 0) {
                input.addAll(factory.generateCertificates(
                        new ByteArrayInputStream(remainingBytes)));
            }
            final Certificate[] original = input.toArray(new Certificate[0]);
            final Certificate[] hacked = CertificateHacker.hackCertificateChain(original, packages);
            if (hacked == null || hacked.length == 0 || hacked == original) {
                return null;
            }

            final AttestationResult result = new AttestationResult();
            result.leafCertificate = hacked[0].getEncoded();
            if (hacked.length > 1) {
                final ByteArrayOutputStream rest = new ByteArrayOutputStream();
                for (int i = 1; i < hacked.length; i++) {
                    rest.write(hacked[i].getEncoded());
                }
                result.remainingChain = rest.toByteArray();
            }
            return result;
        } catch (Exception e) {
            Log.w(TAG, "Failed to process certificate chain for uid=" + uid, e);
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @Override
    public AttestationResult generateSoftwareAttestation(Bundle request) {
        final int uid = Binder.getCallingUid();
        final long token = Binder.clearCallingIdentity();
        byte[] keyBytes = null;
        try {
            if (request == null) return null;
            final TrickyStoreService ts = TrickyStoreService.getInstance();
            if (!ts.hasKeyboxes()) return null;
            final String[] packages = packagesForUid(uid);
            if (!ts.isAttestationTarget(uid, packages)) return null;

            final byte[] challenge = request.getByteArray(AttestationClient.KEY_CHALLENGE);
            if (challenge == null || challenge.length > MAX_ATTESTATION_CHALLENGE_SIZE_BYTES) {
                return null;
            }

            final int securityLevel = request.getInt(AttestationClient.KEY_SECURITY_LEVEL);
            final CertificateGenerator.KeyGenParameters kpParams =
                    new CertificateGenerator.KeyGenParameters();
            kpParams.packages = packages;
            kpParams.algorithm = request.getInt(AttestationClient.KEY_ALGORITHM);
            kpParams.keySize = request.getInt(AttestationClient.KEY_KEY_SIZE);
            kpParams.attestationChallenge = challenge;
            kpParams.attestationApplicationId =
                    request.getByteArray(AttestationClient.KEY_ATTESTATION_APPLICATION_ID);

            ArrayList<Integer> purposes =
                    request.getIntegerArrayList(AttestationClient.KEY_PURPOSES);
            if (purposes != null) kpParams.purpose.addAll(purposes);
            ArrayList<Integer> digests =
                    request.getIntegerArrayList(AttestationClient.KEY_DIGESTS);
            if (digests != null) kpParams.digest.addAll(digests);
            ArrayList<Integer> paddings =
                    request.getIntegerArrayList(AttestationClient.KEY_PADDINGS);
            if (paddings != null) kpParams.padding.addAll(paddings);
            ArrayList<Integer> mgfDigests =
                    request.getIntegerArrayList(AttestationClient.KEY_MGF_DIGESTS);
            if (mgfDigests != null) kpParams.rsaOaepMgfDigest.addAll(mgfDigests);

            if (request.containsKey(AttestationClient.KEY_EC_CURVE)) {
                kpParams.ecCurve = request.getInt(AttestationClient.KEY_EC_CURVE);
                kpParams.ecCurveName = ecCurveToName(kpParams.ecCurve);
            }
            if (request.containsKey(AttestationClient.KEY_RSA_EXPONENT)) {
                kpParams.rsaPublicExponent = BigInteger.valueOf(
                        request.getLong(AttestationClient.KEY_RSA_EXPONENT));
            }
            byte[] serial = request.getByteArray(AttestationClient.KEY_CERT_SERIAL);
            if (serial != null) kpParams.certificateSerial = new BigInteger(serial);
            if (request.containsKey(AttestationClient.KEY_CERT_NOT_BEFORE)) {
                kpParams.certificateNotBefore = new Date(
                        request.getLong(AttestationClient.KEY_CERT_NOT_BEFORE));
            }
            if (request.containsKey(AttestationClient.KEY_CERT_NOT_AFTER)) {
                kpParams.certificateNotAfter = new Date(
                        request.getLong(AttestationClient.KEY_CERT_NOT_AFTER));
            }
            byte[] subject = request.getByteArray(AttestationClient.KEY_CERT_SUBJECT);
            if (subject != null) kpParams.certificateSubject = new X500Principal(subject);

            kpParams.brand = request.getByteArray(AttestationClient.KEY_BRAND);
            kpParams.device = request.getByteArray(AttestationClient.KEY_DEVICE);
            kpParams.product = request.getByteArray(AttestationClient.KEY_PRODUCT);
            kpParams.manufacturer = request.getByteArray(AttestationClient.KEY_MANUFACTURER);
            kpParams.model = request.getByteArray(AttestationClient.KEY_MODEL);

            if (request.getBoolean(AttestationClient.KEY_NO_AUTH_REQUIRED)) {
                KeyParameter p = new KeyParameter();
                p.tag = Tag.NO_AUTH_REQUIRED;
                p.value = KeyParameterValue.boolValue(true);
                kpParams.addUserAuthParameter(p);
            }
            if (request.containsKey(AttestationClient.KEY_USER_AUTH_TYPE)) {
                KeyParameter p = new KeyParameter();
                p.tag = Tag.USER_AUTH_TYPE;
                p.value = KeyParameterValue.hardwareAuthenticatorType(
                        request.getInt(AttestationClient.KEY_USER_AUTH_TYPE));
                kpParams.addUserAuthParameter(p);
            }
            if (request.containsKey(AttestationClient.KEY_AUTH_TIMEOUT)) {
                KeyParameter p = new KeyParameter();
                p.tag = Tag.AUTH_TIMEOUT;
                p.value = KeyParameterValue.integer(
                        request.getInt(AttestationClient.KEY_AUTH_TIMEOUT));
                kpParams.addUserAuthParameter(p);
            }
            if (request.getBoolean(AttestationClient.KEY_TRUSTED_USER_PRESENCE)) {
                KeyParameter p = new KeyParameter();
                p.tag = Tag.TRUSTED_USER_PRESENCE_REQUIRED;
                p.value = KeyParameterValue.boolValue(true);
                kpParams.addUserAuthParameter(p);
            }
            if (request.getBoolean(AttestationClient.KEY_TRUSTED_CONFIRMATION)) {
                KeyParameter p = new KeyParameter();
                p.tag = Tag.TRUSTED_CONFIRMATION_REQUIRED;
                p.value = KeyParameterValue.boolValue(true);
                kpParams.addUserAuthParameter(p);
            }

            final KeyPair kp = CertificateGenerator.generateKeyPair(kpParams);
            if (kp == null) return null;
            final List<Certificate> chain = CertificateGenerator.generateCertificateChain(
                    kp, kpParams, securityLevel, uid);
            if (chain == null || chain.isEmpty()) return null;
            keyBytes = kp.getPrivate().getEncoded();
            if (keyBytes == null) return null;

            final AttestationResult result = new AttestationResult();
            result.leafCertificate = chain.get(0).getEncoded();
            if (chain.size() > 1) {
                final ByteArrayOutputStream rest = new ByteArrayOutputStream();
                for (int i = 1; i < chain.size(); i++) {
                    rest.write(chain.get(i).getEncoded());
                }
                result.remainingChain = rest.toByteArray();
            }
            result.keyData = keyBytes.clone();
            return result;
        } catch (Exception e) {
            Log.w(TAG, "Failed to generate software attestation for uid=" + uid, e);
            return null;
        } finally {
            if (keyBytes != null) {
                Arrays.fill(keyBytes, (byte) 0);
            }
            Binder.restoreCallingIdentity(token);
        }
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
                    result[i] = new String(nameBytes.getOctets(),
                            java.nio.charset.StandardCharsets.UTF_8);
                }
                return result;
            }
        }
        return null;
    }
}
