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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import android.graphics.fonts.FontStyle;
import android.graphics.fonts.FontVariationAxis;
import android.os.LocaleList;
import android.text.FontConfig.Font;
import android.text.FontConfig.FontFamily;
import android.text.FontConfig.NamedFamilyList;

import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class ImportedFontFamilyTest {
    private static final int WGHT = FontVariationAxis.makeTag("wght");
    private static final int SLNT = FontVariationAxis.makeTag("slnt");
    private static final int ITAL = FontVariationAxis.makeTag("ital");
    private static final int ROND = FontVariationAxis.makeTag("ROND");

    private static NamedFamilyList imported(Set<Integer> axes) {
        return ImportedFontFamily.create("sans-serif", new File("custom.ttf"), "Custom",
                new FontStyle(), axes);
    }

    private static List<Font> fonts(NamedFamilyList family) {
        return family.getFamilies().get(0).getFontList();
    }

    private static NamedFamilyList role(String name) {
        Font text = new Font(new File("template.ttf"), null, "GoogleSansFlex-Regular",
                new FontStyle(500, 0), 0, "'wght' 500,'ROND' 100,'opsz' 36", null, 0);
        return new NamedFamilyList(List.of(new FontFamily(List.of(text),
                LocaleList.getEmptyLocaleList(), FontFamily.VARIANT_DEFAULT)), name, "google-sans");
    }

    @Test
    public void singleWeightAxis_keepsWeightDynamic() {
        List<Font> faces = fonts(imported(Set.of(WGHT)));
        assertEquals(1, faces.size());
        assertEquals(Font.VAR_TYPE_AXES_WGHT, faces.get(0).getVarTypeAxes());
        assertEquals("", faces.get(0).getFontVariationSettings());
    }

    @Test
    public void slantOnly_createsItalicPartnerForVariableWeight() {
        List<Font> faces = fonts(imported(Set.of(WGHT, SLNT)));
        assertEquals(2, faces.size());
        assertEquals(FontStyle.FONT_SLANT_ITALIC, faces.get(1).getStyle().getSlant());
        assertEquals("'slnt' -10", faces.get(1).getFontVariationSettings());
        assertEquals(Font.VAR_TYPE_AXES_WGHT, faces.get(1).getVarTypeAxes());
    }

    @Test
    public void nativeItalic_takesPrecedenceOverSlant() {
        List<Font> faces = fonts(imported(Set.of(WGHT, ITAL, SLNT)));
        assertEquals(1, faces.size());
        assertEquals(Font.VAR_TYPE_AXES_WGHT | Font.VAR_TYPE_AXES_ITAL,
                faces.get(0).getVarTypeAxes());
    }

    @Test
    public void fixedBold_keepsItsRealStyle() {
        NamedFamilyList fixed = ImportedFontFamily.create("sans-serif", new File("bold.ttf"),
                "Bold", new FontStyle(700, 0), Set.of());
        List<NamedFamilyList> list = new ArrayList<>(List.of(role("variable-body-large")));
        ImportedFontFamily.applyRoles(list, 1, fixed, Set.of());
        Font face = fonts(list.get(0)).get(0);
        assertEquals(700, face.getStyle().getWeight());
        assertEquals("", face.getFontVariationSettings());
        assertEquals(Font.VAR_TYPE_AXES_NONE, face.getVarTypeAxes());
    }

    @Test
    public void roles_keepOnlySupportedAxesAndLeaveClocksAndUpdatesAlone() {
        NamedFamilyList clock = role("google-sans-flex-clock");
        NamedFamilyList other = role("variable-label-medium");
        List<NamedFamilyList> list = new ArrayList<>(List.of(role("google-sans-flex"),
                role("variable-display-small-emphasized"), clock, other));
        Set<Integer> axes = Set.of(WGHT, ROND);
        ImportedFontFamily.applyRoles(list, 3, imported(axes), axes);
        assertEquals("Custom", fonts(list.get(0)).get(0).getPostScriptName());
        assertEquals("'wght' 500.0,'ROND' 100.0",
                fonts(list.get(1)).get(0).getFontVariationSettings());
        assertEquals("google-sans", list.get(1).getFallback());
        assertSame(clock, list.get(2));
        assertSame(other, list.get(3));
    }
}
