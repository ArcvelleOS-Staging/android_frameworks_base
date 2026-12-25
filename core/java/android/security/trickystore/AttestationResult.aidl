/*
 * SPDX-FileCopyrightText: 2026 ArcvelleOS
 * SPDX-License-Identifier: Apache-2.0
 */

package android.security.trickystore;

/** @hide */
parcelable AttestationResult {
    byte[] leafCertificate;
    byte[] remainingChain;
    byte[] keyData;
}
