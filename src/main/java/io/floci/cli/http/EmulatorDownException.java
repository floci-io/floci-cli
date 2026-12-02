package io.floci.cli.http;

/**
 * The emulator answered its health with the contract's {@code DOWN} (a 503). The message says
 * what it reported but no next step: only the command knows how to select the same instance.
 */
public class EmulatorDownException extends FlociException {

    public EmulatorDownException(String message) {
        super(message, 503);
    }
}
