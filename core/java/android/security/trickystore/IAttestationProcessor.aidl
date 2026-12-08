/*
 * SPDX-FileCopyrightText: 2026 ArcvelleOS
 * SPDX-License-Identifier: Apache-2.0
 */

package android.security.trickystore;

import android.os.Bundle;
import android.security.trickystore.AttestationResult;

/** @hide */
interface IAttestationProcessor {
    /** 0 = none, 1 = leaf hack, 2 = generate */
    int getAttestationMode();
    AttestationResult processCertificateChain(in byte[] leafCertificate, in byte[] remainingChain);
    AttestationResult generateSoftwareAttestation(in Bundle request);
    void noteTeeBroken();
}
