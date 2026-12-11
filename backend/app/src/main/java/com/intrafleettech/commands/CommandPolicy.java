package com.intrafleettech.commands;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which text commands staff may send to a tracker (progress.md P5-5).
 *
 * <p>Only command words on the configured list go out. That list holds reading commands and the two configuration
 * commands; it must not hold anything that switches an output or controls the vehicle, so there is no immobiliser in
 * the pilot. A list of allowed words, not of forbidden ones: Teltonika keeps adding commands.
 *
 * <p>{@code setparam} can change the tracker's own connection settings (APN, server address). A wrong value there
 * cuts the tracker off until someone visits the truck, so those parameters need an explicit confirmation.
 *
 * <p>Traccar sends a command made only of pairs of hexadecimal digits as raw bytes, not as text (its
 * TeltonikaProtocolEncoder, 6.18.1). No allowed command can be mistaken for that: the text must start with a word
 * from the list and every word on it has a letter outside a-f.
 */
public final class CommandPolicy {

    public static final int MAX_LENGTH = 500;

    /** Parameters 2000 to 2099 hold the mobile network and server settings (APN 2001, server 2004 to 2006). */
    private static final int CONNECTION_FIRST = 2000;
    private static final int CONNECTION_LAST = 2099;

    private static final Pattern PRINTABLE = Pattern.compile("^[\\x20-\\x7E]+$");
    private static final Pattern WORD = Pattern.compile("^[a-z][a-z0-9_]{1,30}$");
    private static final Pattern HEX_ONLY = Pattern.compile("^[0-9a-f]+$");
    /** One "id:value" pair of setparam; pairs are separated by semicolons. */
    private static final Pattern PAIR = Pattern.compile("^\\s*(\\d{1,6})\\s*:(.*)$", Pattern.DOTALL);

    private final Set<String> allowed;

    public CommandPolicy(List<String> allowedWords) {
        List<String> words = new ArrayList<>();
        for (String word : allowedWords == null ? List.<String>of() : allowedWords) {
            String clean = word.trim().toLowerCase(Locale.ROOT);
            if (clean.isEmpty()) {
                continue;
            }
            if (!WORD.matcher(clean).matches() || HEX_ONLY.matcher(clean).matches()) {
                throw new IllegalArgumentException("ift.commands.allowed: '" + word + "' is not a usable command word");
            }
            words.add(clean);
        }
        this.allowed = Set.copyOf(words);
    }

    /** A refusal with a message for the person who typed the command. */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    public Set<String> allowed() {
        return allowed;
    }

    /**
     * The command as it will be sent: trimmed, its command word in lower case.
     *
     * @param confirmConnectionChange the caller has confirmed a change to the tracker's connection settings
     * @throws Refused if the command may not be sent
     */
    public String check(String text, boolean confirmConnectionChange) {
        String command = text == null ? "" : text.trim();
        if (command.isEmpty()) {
            throw new Refused("Type a command");
        }
        if (command.length() > MAX_LENGTH) {
            throw new Refused("A command is at most " + MAX_LENGTH + " characters");
        }
        if (!PRINTABLE.matcher(command).matches()) {
            throw new Refused("A command is plain text on one line: letters, digits and punctuation only");
        }
        int space = command.indexOf(' ');
        String word = (space < 0 ? command : command.substring(0, space)).toLowerCase(Locale.ROOT);
        String rest = space < 0 ? "" : command.substring(space + 1).trim();
        if (!allowed.contains(word)) {
            throw new Refused("'" + word + "' is not a command that may be sent. Allowed: "
                    + String.join(", ", allowed.stream().sorted().toList()));
        }
        if (word.equals("getparam") && rest.isEmpty()) {
            throw new Refused("getparam needs a parameter number, for example: getparam 2004");
        }
        if (word.equals("setparam")) {
            checkSetparam(rest, confirmConnectionChange);
        }
        return rest.isEmpty() ? word : word + " " + rest;
    }

    private static void checkSetparam(String rest, boolean confirmConnectionChange) {
        if (rest.isEmpty()) {
            throw new Refused("setparam needs a parameter and a value, for example: setparam 10005:120");
        }
        List<Integer> connection = new ArrayList<>();
        for (String pair : rest.split(";")) {
            if (pair.isBlank()) {
                continue;
            }
            Matcher matcher = PAIR.matcher(pair);
            if (!matcher.matches()) {
                throw new Refused("setparam takes number:value pairs separated by semicolons; '" + pair.trim()
                        + "' is not one");
            }
            int id = Integer.parseInt(matcher.group(1));
            if (id >= CONNECTION_FIRST && id <= CONNECTION_LAST) {
                connection.add(id);
            }
        }
        if (!connection.isEmpty() && !confirmConnectionChange) {
            throw new Refused("Parameters " + connection + " are the tracker's network and server settings. A wrong "
                    + "value cuts the tracker off until someone visits the vehicle. Confirm the change to send it.");
        }
    }
}
