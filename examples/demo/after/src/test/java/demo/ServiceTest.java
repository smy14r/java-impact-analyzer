package demo;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class ServiceTest {
    @Test
    void returnsDoubleTheInput() {
        assertEquals(42, new Service().calculate());
    }
}
