package io.floci.cli.http;

/**
 * The emulator answered its health with a 503 that still says {@code UP}. The answer contradicts
 * itself, so the message is a plain 503's; the type tells a command that an emulator answered,
 * so its logs, not {@code start}, say why it cannot serve.
 */
public class EmulatorUnavailableException extends FlociException {

    public EmulatorUnavailableException(String message) {
        super(message, 503);
    }
}
