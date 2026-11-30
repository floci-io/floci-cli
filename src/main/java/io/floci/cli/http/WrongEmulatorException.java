package io.floci.cli.http;

/**
 * The endpoint answered as another Floci emulator than the one the command is for (its health
 * names another {@code cloud}). Retrying cannot help, so {@code wait} stops on it.
 */
public class WrongEmulatorException extends FlociException {

    public WrongEmulatorException(String message) {
        super(message);
    }
}
