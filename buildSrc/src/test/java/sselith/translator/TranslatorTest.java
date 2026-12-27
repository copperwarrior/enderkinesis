package sselith.translator;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TranslatorTest {

    private static Path projectRoot;
    private static Path dictPath;
    private static Path posModel;
    private static Path lemmaDict;
    private static Translator translator;

    @BeforeAll
    static void setUpPaths() {
        projectRoot = findProjectRoot();
        dictPath = projectRoot.resolve(
                "common/src/main/resources/assets/enderkinesis/texts/sselith/dictionary/sselith_dictionary.json");
        posModel = projectRoot.resolve("buildSrc/src/main/resources/models/en-pos-maxent.bin");
        lemmaDict = projectRoot.resolve("buildSrc/src/main/resources/models/en-lemmatizer.dict");
    }

    private static Path findProjectRoot() {
        Path p = Paths.get("").toAbsolutePath();
        while (p != null) {
            if (Files.exists(p.resolve("settings.gradle.kts"))
                    || Files.exists(p.resolve("settings.gradle"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("Could not locate project root from " + Paths.get("").toAbsolutePath());
    }

    // One instance serves every test: the models load slowly, and a call leaves no state for the next.
    private static Translator translator() throws IOException {
        if (translator == null) {
            translator = new Translator(SselithDictionary.load(dictPath), posModel, lemmaDict);
        }
        return translator;
    }

    private static void assumeModels() {
        assumeTrue(Files.exists(posModel) && Files.exists(lemmaDict),
                "OpenNLP models not present; run :common:downloadSselithModels to enable this test.");
    }

    @Test
    void positionalPlaceholdersPreservedInOrder() throws IOException {
        assumeModels();
        String out = translator().translate("Gave %1$s × %2$d to %3$s");
        assertTrue(out.contains("%1$s"), "Expected %1$s preserved. Got: " + out);
        assertTrue(out.contains("%2$d"), "Expected %2$d preserved. Got: " + out);
        assertTrue(out.contains("%3$s"), "Expected %3$s preserved. Got: " + out);
        assertTrue(out.indexOf("%1$s") < out.indexOf("%2$d")
                        && out.indexOf("%2$d") < out.indexOf("%3$s"),
                "Placeholder order must be preserved. Got: " + out);
    }

    @Test
    void sketchTagsPassThroughUntranslated() throws IOException {
        assumeModels();
        String tag = "[sketch=minecraft:oak_stairs[facing=north] size=60 seed=3]";
        String entity = "[sketch:entity=minecraft:sheep{CustomName:'\"%s book\"'}]";
        String out = translator().translate("The book shows " + tag + "\n" + entity + " here.");
        assertTrue(out.contains(tag), "Expected the block tag as written. Got: " + out);
        assertTrue(out.contains(entity), "Expected the entity tag as written. Got: " + out);
    }

    @Test
    void escapedPercentAndPlaceholdersPreserved() throws IOException {
        assumeModels();
        String out = translator().translate("%s is %d%% complete");
        assertTrue(out.contains("%s"), "Expected %s preserved. Got: " + out);
        assertTrue(out.contains("%d"), "Expected %d preserved. Got: " + out);
        assertTrue(out.contains("%%"), "Expected escaped %% preserved. Got: " + out);
    }

    @Test
    void placeholderSurvivesAlongsideTranslatedWords() throws IOException {
        assumeModels();
        String out = translator().translate("Saved %s items");
        assertTrue(out.contains("%s"), "Expected %s preserved. Got: " + out);
    }
}
