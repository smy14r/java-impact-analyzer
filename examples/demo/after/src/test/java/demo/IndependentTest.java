package demo;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class IndependentTest {
    @Test
    void returnsSeven() {
        assertEquals(7, new Independent().calculate());
    }
}
