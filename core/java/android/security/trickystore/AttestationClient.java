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

import android.app.ActivityManager;
import android.app.IActivityManager;
import android.hardware.security.keymint.KeyParameter;
import android.hardware.security.keymint.Tag;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * App-side access to {@link CertProcessorService}. The keybox never leaves system_server.
 *
 * @hide
 */
public final class AttestationClient {
    private static final String TAG = "AttestationClient";

    public static final int MODE_NONE = 0;
    public static final int MODE_LEAF_HACK = 1;
    public static final int MODE_GENERATE = 2;

    static final String KEY_SECURITY_LEVEL = "security_level";
    static final String KEY_ALGORITHM = "algorithm";
    static final String KEY_KEY_SIZE = "key_size";
    static final String KEY_PURPOSES = "purposes";
    static final String KEY_DIGESTS = "digests";
    static final String KEY_PADDINGS = "paddings";
    static final String KEY_MGF_DIGESTS = "mgf_digests";
    static final String KEY_EC_CURVE = "ec_curve";
    static final String KEY_RSA_EXPONENT = "rsa_exponent";
    static final String KEY_CERT_SERIAL = "cert_serial";
    static final String KEY_CERT_NOT_BEFORE = "cert_not_before";
    static final String KEY_CERT_NOT_AFTER = "cert_not_after";
    static final String KEY_CERT_SUBJECT = "cert_subject";
    static final String KEY_CHALLENGE = "challenge";
    static final String KEY_BRAND = "brand";
    static final String KEY_DEVICE = "device";
    static final String KEY_PRODUCT = "product";
    static final String KEY_MANUFACTURER = "manufacturer";
    static final String KEY_MODEL = "model";
    static final String KEY_NO_AUTH_REQUIRED = "no_auth_required";
    static final String KEY_USER_AUTH_TYPE = "user_auth_type";
    static final String KEY_AUTH_TIMEOUT = "auth_timeout";
    static final String KEY_TRUSTED_USER_PRESENCE = "trusted_user_presence";
    static final String KEY_TRUSTED_CONFIRMATION = "trusted_confirmation";
    static final String KEY_ATTESTATION_APPLICATION_ID = "attestation_application_id";

    private static volatile IAttestationProcessor sProcessor;

    private AttestationClient() {}

    private static IAttestationProcessor getProcessor() throws RemoteException {
        IAttestationProcessor processor = sProcessor;
        if (processor != null && processor.asBinder().isBinderAlive()) {
            return processor;
        }
        IActivityManager am = ActivityManager.getService();
        if (am == null) return null;
        IBinder binder = am.getSpoofAttestationProcessor();
        processor = binder == null ? null : IAttestationProcessor.Stub.asInterface(binder);
        sProcessor = processor;
        return processor;
    }

    public static int getAttestationMode() {
        final long token = Binder.clearCallingIdentity();
        try {
            IAttestationProcessor processor = getProcessor();
            return processor == null ? MODE_NONE : processor.getAttestationMode();
        } catch (DeadObjectException e) {
            sProcessor = null;
            return MODE_NONE;
        } catch (Exception e) {
            Log.w(TAG, "Failed to query attestation mode", e);
            return MODE_NONE;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    public static void noteTeeBroken() {
        final long token = Binder.clearCallingIdentity();
        try {
            IAttestationProcessor processor = getProcessor();
            if (processor != null) {
                processor.noteTeeBroken();
            }
        } catch (DeadObjectException e) {
            sProcessor = null;
        } catch (Exception e) {
            Log.w(TAG, "Failed to report broken TEE state", e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Re-signs an attested chain if needed; returns {@code chain} itself otherwise. */
    public static Certificate[] processChain(Certificate[] chain) {
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)
                || ((X509Certificate) chain[0]).getExtensionValue(
                        CertificateGenerator.ATTESTATION_OID.getId()) == null) {
            return chain;
        }
        final long token = Binder.clearCallingIdentity();
        try {
            IAttestationProcessor processor = getProcessor();
            if (processor == null) return chain;

            byte[] leafBytes = chain[0].getEncoded();
            ByteArrayOutputStream rest = new ByteArrayOutputStream();
            for (int i = 1; i < chain.length; i++) {
                rest.write(chain[i].getEncoded());
            }
            AttestationResult out = processor.processCertificateChain(leafBytes, rest.toByteArray());
            if (out == null || out.leafCertificate == null
                    || Arrays.equals(leafBytes, out.leafCertificate)) {
                return chain;
            }
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            List<Certificate> result = new ArrayList<>();
            result.add(factory.generateCertificate(
                    new ByteArrayInputStream(out.leafCertificate)));
            if (out.remainingChain != null && out.remainingChain.length > 0) {
                result.addAll(factory.generateCertificates(
                        new ByteArrayInputStream(out.remainingChain)));
            }
            return result.toArray(new Certificate[0]);
        } catch (DeadObjectException e) {
            sProcessor = null;
            return chain;
        } catch (Exception e) {
            Log.w(TAG, "Failed to process certificate chain", e);
            return chain;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Returns a new key with a signed chain, or null if this process is not eligible. */
    public static AttestationResult generateSoftwareAttestation(
            Collection<KeyParameter> params, int securityLevel) {
        final long token = Binder.clearCallingIdentity();
        try {
            IAttestationProcessor processor = getProcessor();
            if (processor == null) return null;
            return processor.generateSoftwareAttestation(packRequest(params, securityLevel));
        } catch (DeadObjectException e) {
            sProcessor = null;
            return null;
        } catch (Exception e) {
            Log.w(TAG, "Software attestation unavailable", e);
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static Bundle packRequest(Collection<KeyParameter> params, int securityLevel) {
        Bundle b = new Bundle();
        b.putInt(KEY_SECURITY_LEVEL, securityLevel);
        ArrayList<Integer> purposes = new ArrayList<>();
        ArrayList<Integer> digests = new ArrayList<>();
        ArrayList<Integer> paddings = new ArrayList<>();
        ArrayList<Integer> mgfDigests = new ArrayList<>();
        for (KeyParameter p : params) {
            if (p == null || p.value == null) continue;
            switch (p.tag) {
                case Tag.ALGORITHM:
                    b.putInt(KEY_ALGORITHM, p.value.getAlgorithm());
                    break;
                case Tag.KEY_SIZE:
                    b.putInt(KEY_KEY_SIZE, p.value.getInteger());
                    break;
                case Tag.PURPOSE:
                    purposes.add(p.value.getKeyPurpose());
                    break;
                case Tag.DIGEST:
                    digests.add(p.value.getDigest());
                    break;
                case Tag.PADDING:
                    int pad = p.value.getPaddingMode();
                    if (!paddings.contains(pad)) paddings.add(pad);
                    break;
                case Tag.RSA_OAEP_MGF_DIGEST:
                    mgfDigests.add(p.value.getDigest());
                    break;
                case Tag.EC_CURVE:
                    b.putInt(KEY_EC_CURVE, p.value.getEcCurve());
                    break;
                case Tag.RSA_PUBLIC_EXPONENT:
                    b.putLong(KEY_RSA_EXPONENT, p.value.getLongInteger());
                    break;
                case Tag.CERTIFICATE_SERIAL:
                    b.putByteArray(KEY_CERT_SERIAL, p.value.getBlob());
                    break;
                case Tag.CERTIFICATE_NOT_BEFORE:
                    b.putLong(KEY_CERT_NOT_BEFORE, p.value.getDateTime());
                    break;
                case Tag.CERTIFICATE_NOT_AFTER:
                    b.putLong(KEY_CERT_NOT_AFTER, p.value.getDateTime());
                    break;
                case Tag.CERTIFICATE_SUBJECT:
                    b.putByteArray(KEY_CERT_SUBJECT, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_CHALLENGE:
                    b.putByteArray(KEY_CHALLENGE, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_APPLICATION_ID:
                    b.putByteArray(KEY_ATTESTATION_APPLICATION_ID, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_ID_BRAND:
                    b.putByteArray(KEY_BRAND, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_ID_DEVICE:
                    b.putByteArray(KEY_DEVICE, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_ID_PRODUCT:
                    b.putByteArray(KEY_PRODUCT, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_ID_MANUFACTURER:
                    b.putByteArray(KEY_MANUFACTURER, p.value.getBlob());
                    break;
                case Tag.ATTESTATION_ID_MODEL:
                    b.putByteArray(KEY_MODEL, p.value.getBlob());
                    break;
                case Tag.NO_AUTH_REQUIRED:
                    b.putBoolean(KEY_NO_AUTH_REQUIRED, true);
                    break;
                case Tag.USER_AUTH_TYPE:
                    b.putInt(KEY_USER_AUTH_TYPE, p.value.getHardwareAuthenticatorType());
                    break;
                case Tag.AUTH_TIMEOUT:
                    b.putInt(KEY_AUTH_TIMEOUT, p.value.getInteger());
                    break;
                case Tag.TRUSTED_USER_PRESENCE_REQUIRED:
                    b.putBoolean(KEY_TRUSTED_USER_PRESENCE, true);
                    break;
                case Tag.TRUSTED_CONFIRMATION_REQUIRED:
                    b.putBoolean(KEY_TRUSTED_CONFIRMATION, true);
                    break;
                default:
                    break;
            }
        }
        b.putIntegerArrayList(KEY_PURPOSES, purposes);
        b.putIntegerArrayList(KEY_DIGESTS, digests);
        b.putIntegerArrayList(KEY_PADDINGS, paddings);
        b.putIntegerArrayList(KEY_MGF_DIGESTS, mgfDigests);
        return b;
    }
}
