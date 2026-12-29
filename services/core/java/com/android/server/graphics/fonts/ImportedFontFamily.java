/*
 * Copyright (C) 2026 The ArcvelleOS Project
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

package com.android.server.graphics.fonts;

import android.graphics.fonts.FontStyle;
import android.graphics.fonts.FontVariationAxis;
import android.os.LocaleList;
import android.text.FontConfig.Font;
import android.text.FontConfig.FontFamily;
import android.text.FontConfig.NamedFamilyList;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Rebuilds a picker import from its saved file and the current product typography. */
final class ImportedFontFamily {
    private static final int WGHT = FontVariationAxis.makeTag("wght");
    private static final int ITAL = FontVariationAxis.makeTag("ital");
    private static final int SLNT = FontVariationAxis.makeTag("slnt");

    private ImportedFontFamily() {}

    static NamedFamilyList create(String name, File file, String psName, FontStyle style,
            Set<Integer> axes) {
        // Let Minikin select the requested weight, including intermediate accessibility weights.
        int variable = axes.contains(WGHT) ? Font.VAR_TYPE_AXES_WGHT : Font.VAR_TYPE_AXES_NONE;
        if (variable != 0 && axes.contains(ITAL)) {
            variable |= Font.VAR_TYPE_AXES_ITAL;
        }
        List<Font> faces = new ArrayList<>(2);
        faces.add(new Font(file, null, psName, style, 0, "", null, variable));
        // slnt is a continuous angle, not Minikin's binary ital axis.
        if (style.getSlant() == FontStyle.FONT_SLANT_UPRIGHT
                && (variable & Font.VAR_TYPE_AXES_ITAL) == 0
                && (axes.contains(SLNT) || axes.contains(ITAL))) {
            FontStyle italic = new FontStyle(style.getWeight(), FontStyle.FONT_SLANT_ITALIC);
            String angle = axes.contains(ITAL) ? "'ital' 1" : "'slnt' -10";
            faces.add(new Font(file, null, psName, italic, 0, angle, null, variable));
        }
        return new NamedFamilyList(List.of(new FontFamily(faces, LocaleList.getEmptyLocaleList(),
                FontFamily.VARIANT_DEFAULT)), name, null);
    }

    // Only adapt product templates. Leave other updates, locale fallbacks and clocks alone.
    // Deriving these on load also handles imports saved before variable fonts were supported.
    static void applyRoles(List<NamedFamilyList> families, int productCount,
            NamedFamilyList imported, Set<Integer> supported) {
        Font source = imported.getFamilies().get(0).getFontList().get(0);
        for (int i = 0; i < productCount; i++) {
            NamedFamilyList template = families.get(i);
            String name = template.getName();
            if ("google-sans-flex".equals(name)) {
                List<FontFamily> chain = new ArrayList<>(template.getFamilies());
                if (!chain.isEmpty()) {
                    chain.set(0, imported.getFamilies().get(0));
                    families.set(i, new NamedFamilyList(chain, name, template.getFallback()));
                }
                continue;
            }
            if (name == null || !(name.startsWith("variable-display-")
                    || name.startsWith("variable-headline-") || name.startsWith("variable-title-")
                    || name.startsWith("variable-body-") || name.startsWith("variable-label-"))
                    || template.getFamilies().size() != 1) {
                continue;
            }
            FontFamily role = template.getFamilies().get(0);
            if (role.getFontList().isEmpty()
                    || !"GoogleSansFlex-Regular".equals(role.getFontList().get(0)
                            .getPostScriptName())) {
                continue;
            }
            List<Font> faces = new ArrayList<>();
            for (Font face : role.getFontList()) {
                List<FontVariationAxis> axes = FontVariationAxis.fromFontVariationSettingsForList(
                        face.getFontVariationSettings());
                axes.removeIf(axis -> !supported.contains(axis.getOpenTypeTagValue()));
                boolean weighted = supported.contains(WGHT);
                faces.add(new Font(source.getFile(), null, source.getPostScriptName(),
                        weighted ? face.getStyle() : source.getStyle(), 0,
                        FontVariationAxis.toFontVariationSettings(axes), null,
                        Font.VAR_TYPE_AXES_NONE));
                if (!weighted) break;
            }
            FontFamily mapped = new FontFamily(faces, role.getLocaleList(), role.getVariant());
            families.set(i, new NamedFamilyList(List.of(mapped), name, template.getFallback()));
        }
    }
}
