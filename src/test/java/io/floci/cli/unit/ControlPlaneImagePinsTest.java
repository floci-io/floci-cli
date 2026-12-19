package io.floci.cli.unit;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ControlPlaneImagePinsTest {
    @Test
    void bothImageGenerationsAreImmutableForEveryProduct() throws Exception {
        Set<String> products = new HashSet<>();
        for (String line : Files.readAllLines(Path.of("src/test/resources/contracts/control-plane-images.tsv"))) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] row = line.split("\\s+");
            assertEquals(3, row.length, line);
            assertTrue(products.add(row[0]), "duplicate product: " + row[0]);
            for (String reference : List.of(row[1], row[2])) {
                assertTrue(reference.matches("floci/floci(?:-az|-gcp|-oci)?:[0-9.]+@sha256:[a-f0-9]{64}"), reference);
            }
            assertNotEquals(row[1], row[2], "contract and pre-contract images must differ");
        }
        assertEquals(Set.of("aws", "az", "gcp", "oci"), products);
    }
}
