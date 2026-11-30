package hyphenated.commands;

import hyphenated.*;
import hyphenated.json.DraftJson;
import hyphenated.util.MySorensenDice;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class PickCommand extends ListenerAdapter {
    private static final Logger logger = LoggerFactory.getLogger(PickCommand.class);

    public static final String CMD = "pick";
    private static final Collection<Message.MentionType> userMentions =  Collections.singleton(Message.MentionType.USER);

    // 8 drafters times 46 rounds is 368 picks in a standard draft
    private static final int draftSize = 368;
    // the seat indexes 1 throuh 8, each 46 times, defining the pick order for the draft
    private static final int[] normalPickOrder;
    private static final int[] nycPickOrder;

    static {
        // normal drafts are snake pick order. seat 1 to 8, then 8 to 1, repeat until the end
        normalPickOrder = new int[draftSize];
        for (int round = 0; round < 23; ++round) {
            // first half of each "double round" of 16 picks goes from 1 to 8
            for (int i = 0; i < 8; ++i) {
                normalPickOrder[round*16 + i] = i + 1;
            }
            // second half goes from 8 to 1
            for (int i = 0; i < 8; ++i) {
                normalPickOrder[round*16 + 8 + i] = 8 - i;
            }
        }

        // nyc style is seat 8 to 1 for ONLY the first round of picks, then 1 to 8 for the whole rest of the draftd
        nycPickOrder = new int[draftSize];
        // first round
        for (int i = 0; i < 8; ++i) {
            nycPickOrder[i] = 8 - i;
        }
        // all other rounds
        for (int round = 1; round < 46; ++round) {
            for (int i = 0; i < 8; ++i) {
                nycPickOrder[round*8 + i] = i + 1;
            }
        }
        int x=0;
    }

    private static class Responses {
        @Nullable public String publicReply;
        @NotNull public String ephemeralReply;

        public Responses() {
        }

        public static Responses publicMsg(String publicReply) {
            Responses r = new Responses();
            r.publicReply = publicReply;
            r.ephemeralReply = "Done";
            return r;
        }

        public static Responses privateMsg(String ephemeralReply) {
            Responses r = new Responses();
            r.publicReply = null;
            r.ephemeralReply = ephemeralReply;
            return r;
        }

        public static Responses msg(String ephemeralReply, String publicReply) {
            Responses r = new Responses();
            r.publicReply = publicReply;
            r.ephemeralReply = ephemeralReply;
            return r;
        }

    }
    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (event.getName().equals(CMD)) {
            InteractionHook hook = event.getHook();
            event.deferReply(true).queue();

            // we have two replies, an ephemeral one that only the picker sees, and a public one.
            // the ephemeral one may contain their secret preloads
            Responses responses = handleAndMakeReply(event);
            hook.sendMessage(responses.ephemeralReply).queue();

            if (responses.publicReply != null) {
                MessageCreateData mcd = new MessageCreateBuilder()
                        .setContent(responses.publicReply)
                        .setAllowedMentions(userMentions)
                        .build();
                hook.sendMessage(mcd).queue();
            }
        }
    }

    private @Nullable String getSheetPick(List<List<String>> picks, int seat, int row) {
        List<String> playerPicks = picks.get(seat-1);
        if (playerPicks.size() <= row) {
            return null;
        }
        return playerPicks.get(row);
    }

    private synchronized Responses handleAndMakeReply(SlashCommandInteractionEvent event) {
        String channelId = event.getMessageChannel().getId();
        Draft draft = Rotobot.drafts.get(channelId);
        String username = event.getUser().getName();
        String usertag = event.getUser().getAsTag();

        if (draft == null) {
            return Responses.publicMsg("I don't know of a draft happening in this channel");
        }
        try {
            // update the draft from the sheet to make sure it's all fresh
            draft = GSheets.readFromSheet(draft.sheetId);
            Rotobot.drafts.put(channelId, draft);
        } catch (Exception e) {
            String msg = "Unexpected error while refreshing the sheet before your pick";
            logger.error(msg, e);
            return Responses.publicMsg(msg);
        }

        if (!draft.players.containsKey(usertag)) {
            return Responses.publicMsg(username + ", you're not in this draft");
        }

        DraftJson draftJson;
        try {
            draftJson = Rotobot.draftJsonDAO.getDraftJsonBySheetId(draft.sheetId);
        } catch (Exception e) {
            String msg = "Error while trying to load draft info from local disk";
            logger.error(msg, e);
            return Responses.publicMsg(msg);
        }

        OptionMapping mapping = event.getOption("card");
        if (mapping == null) {
            return Responses.publicMsg("I couldn't get the card parameter from discord (???)");
        }

        List<String> cardParamsUpper = new ArrayList<>(6);

        String param = mapping.getAsString();
        String card = Rotobot.cardsLowerToCaps.get(Rotobot.simplifyName(param));
        if (StringUtils.isBlank(card)) {
            return Responses.privateMsg("I don't recognize \"" + param + "\" as a magic card in the scryfall data");
        }
        cardParamsUpper.add(card);
        String cardLower = Rotobot.simplifyName(card);


        for (int i = 2; i <= 6; ++i) {
            OptionMapping preloadMapping = event.getOption("card" + i);
            if (preloadMapping != null) {
                String preloadParam = preloadMapping.getAsString();
                String preloadCard = Rotobot.cardsLowerToCaps.get(Rotobot.simplifyName(preloadParam));
                if (StringUtils.isBlank(preloadCard)) {
                    return Responses.privateMsg("I don't recognize \"" + preloadParam + "\" as a magic card in the scryfall data");
                }
                cardParamsUpper.add(preloadCard);
            }
        }

        Set<String> cardsSeenInThisPick = new HashSet<>();
        for (String card_i : cardParamsUpper) {

            String card_i_lower = Rotobot.simplifyName(card_i);
            if (!draft.legalCardsTrie.containsKey(card_i_lower)) {
                return Responses.privateMsg(card_i + " isn't legal in this draft");
            } else if (draft.pickedCards.contains(card_i_lower)) {
                return Responses.privateMsg(card_i + " was already picked");
            } else if (cardsSeenInThisPick.contains(card_i)) {
                return Responses.privateMsg("You can't pick " + card_i + " twice");
            }
            cardsSeenInThisPick.add(card_i);
        }

        Draft.Player pickingPlayer = draft.players.get(usertag);

        int[] pickOrder;
        if (draft.snakeStyle == SnakeStyle.NORMAL) {
            pickOrder = normalPickOrder;
        } else if (draft.snakeStyle == SnakeStyle.NYC) {
            pickOrder = nycPickOrder;
        } else {
            return Responses.publicMsg("Unrecognized snake style: " + draft.snakeStyle.name());
        }
        StringBuilder message = new StringBuilder();
        List<String> cardsPreloadedInThisPick = new ArrayList<>(cardParamsUpper);
        int firstChangedRow = -1;
        int firstChangedSeat = -1;
        // first, try to find where this pick itself goes
        int idx = 0;
        for (idx = 0; idx < draftSize; ++idx) {
            int seat = pickOrder[idx];
            int row = idx / 8; // integer division
            String sheetPick = getSheetPick(draft.picks, seat, row);
            if(StringUtils.isBlank(sheetPick)) {
                // we found the first open cell in the sheet
                if (pickingPlayer.seat != seat) {
                    // all they're doing is preloading. we should process nothing now except changing their preloads.
                    draftJson.preloads.put(usertag, cardsPreloadedInThisPick);
                    String preloadMessage = getPreloadMessage(cardsPreloadedInThisPick);
                    try {
                        Rotobot.draftJsonDAO.setPlayerPreload(draft.sheetId, usertag, cardParamsUpper);
                    } catch (Exception e) {
                        String msg = "Unexpected error while trying to process preload of " + usertag;
                        logger.error(msg, e);
                        return Responses.publicMsg(msg);
                    }
                    return Responses.privateMsg(preloadMessage);
                }
                // they picked a card, so the first card is not a preload
                cardsPreloadedInThisPick.remove(0);
                draftJson.preloads.put(usertag, cardsPreloadedInThisPick);
                firstChangedRow = row;
                firstChangedSeat = seat;
                draft.pickedCards.add(cardLower);
                draft.picks.get(seat-1).add(cardLower);
                if (idx % 8 == 0) {
                    int round = row + 1;
                    message.append("__Round " + round + "__\n");
                }
                message.append(username + " picks [" + card + "](" + scryfallUrl(card) + ")");

                break;
            }
        }
        int currentPickIdx = idx;
        // second, check ALL subsequent cells. if any of them are nonempty, something is weird and we dont do preloads
        boolean laterCellsArePopulated = false;
        for (int i = currentPickIdx + 1; i < draftSize; ++i) {
            int seat = pickOrder[i];
            int row = i / 8; // integer division
            String sheetPick = getSheetPick(draft.picks, seat, row);
            if (!StringUtils.isBlank(sheetPick)) {
                laterCellsArePopulated = true;
                break;
            }
        }

        int preloadsProcessed = 0;
        // cardsToSend is only needed when preloads exist
        List<List<Object>> cardsToSend = new ArrayList<>();
        ArrayList<Object> firstSendRow = new ArrayList<>(8);

        for (int ii = 0; ii < 8; ++ii) {
            firstSendRow.add(com.google.api.client.util.Data.NULL_STRING); // special google sheets api null string for "don't change"
        }
        cardsToSend.add(firstSendRow);
        firstSendRow.set(firstChangedSeat-1, card);

        @Nullable String playerIdToPing = null;
        boolean stillPickersTurn = false;
        if (laterCellsArePopulated) {
            message.append("\nThere are unexpected picks already placed AFTER this. Double-check the sheet.");
        } else {
            // third, check for preloads following the pick and process them
            for (int i = currentPickIdx + 1; i < draftSize; ++i) {
                int seat = pickOrder[i];
                int row = i / 8; // integer division
                String preloaderTag = draft.players.get(seat - 1);
                String preloaderId = draft.players.getValue(seat - 1).discordId;
                @Nullable List<String> playerPreloads = draftJson.preloads.get(preloaderTag);
                int relativeRowIdx = row - firstChangedRow;
                if (cardsToSend.size() <= relativeRowIdx) {
                    ArrayList<Object> newRow = new ArrayList<>(8);
                    for (int ii = 0; ii < 8; ++ii) {
                        newRow.add(com.google.api.client.util.Data.NULL_STRING); // special google sheets api null string for "don't change"
                    }
                    cardsToSend.add(newRow);
                }
                List<Object> currentRow = cardsToSend.get(relativeRowIdx);
                if (playerPreloads == null || playerPreloads.isEmpty()) {
                    // they have no preload, so we're done with preloads
                    // figure out who to ping, if anyone

                    // prevSeat != seat is checking "did they just make the first pick of a doublepick"
                    // if they are, we don't need to ping them, they know they're a doublepicker

                    // BUT it's possible for a doublepicker to make a single preload.
                    // if they did that, then we DO want to ping them. so always ping someone if preloads happened
                    int prevSeat = pickOrder[i-1];
                    if (prevSeat != seat || preloadsProcessed > 0) {
                        playerIdToPing = preloaderId; // the person who might have made the next preload, but didn't
                    } else {
                        stillPickersTurn = true; // don't PING them, but comment about it
                    }
                    break;
                } else {
                    // fire this preload
                    String preloadCardGiven = playerPreloads.remove(0);
                    String preloadLower = Rotobot.simplifyName(preloadCardGiven);
                    String preloadCard = Rotobot.cardsLowerToCaps.get(preloadLower);
                    // set playerIdToPing to null in these failure cases because we are pinging them inside the message right here.
                    if (StringUtils.isBlank(preloadCard)) {
                        playerIdToPing = null;
                        message.append("\n<@" + preloaderId + "> preloaded \"" + preloadLower + "\" but now I don't recognize it as a magic card in the scryfall data (???)");
                        break;
                    }
                    if (!draft.legalCardsTrie.containsKey(preloadLower)) {
                        playerIdToPing = null;
                        message.append("\n<@" + preloaderId + "> preloaded \"" + preloadCard + "\" but it isn't legal in this draft (???)");
                        break;
                    }
                    if (draft.pickedCards.contains(preloadLower)) {
                        playerIdToPing = null;
                        String sniperName = "someone";
                        for (int sniperSeat = 0; sniperSeat < 8; ++sniperSeat) {
                            List<String> otherPlayerPicks = draft.picks.get(sniperSeat);
                            if (otherPlayerPicks.contains(preloadLower)) {
                                String sniperTag = draft.players.get(sniperSeat);
                                sniperName = Rotobot.stripHashSuffix(sniperTag);
                                break;
                            }
                        }
                        message.append("\n<@" + preloaderId + "> preloaded \"" + preloadCard + "\" but " + sniperName + " sniped it");
                        playerPreloads.clear(); //all their preloads are now invalid if they got sniped
                        break;
                    }

                    if (i % 8 == 0) {
                        int round = row + 1;
                        message.append("\n__Round " + round + "__");
                    }
                    draft.pickedCards.add(preloadLower);
                    draft.picks.get(seat-1).add(preloadLower);
                    currentRow.set(seat-1, preloadCard);
                    ++preloadsProcessed;
                    String preloaderTagDisplay = Rotobot.stripHashSuffix(preloaderTag);
                    String verb = "preloaded";
                    if (preloaderTag.equals(usertag)) {
                        verb = "picks";
                    }
                    message.append("\n" + preloaderTagDisplay + " " + verb + " [" + preloadCard + "](" + scryfallUrl(preloadCard) + ")");
                }
            }
        }

        try {
            if (preloadsProcessed == 0) {
                // no preloads were processed. so just send one pick
                String cellCoord = cellCoord(firstChangedSeat, firstChangedRow);
                int updatedCells = GSheets.writePick(draft.sheetId, cellCoord, card);
                if (updatedCells != 1) {
                    return Responses.publicMsg("The google sheets api said " + updatedCells + " cells were updated. It should be 1. There's a problem");
                }
            } else {

                // the 0th row is at "row 2" in the actual spreadsheet
                int firstChangedSheetRow = firstChangedRow + 2;
                int lastChangedSheetRow = firstChangedSheetRow + cardsToSend.size() - 1;
                String cellsRange = "C" + firstChangedSheetRow + ":" + "J" + lastChangedSheetRow;

                int updatedCells = GSheets.writePickRows(draft.sheetId, cellsRange, cardsToSend);
                int expectedUpdate = preloadsProcessed + 1;
                if (updatedCells != expectedUpdate) {
                    return Responses.publicMsg("The google sheets api said " + updatedCells + " cells were updated. It should be " + expectedUpdate + ". There's a problem");
                }
            }
        } catch (Exception e) {
            String msg = "unexpected error while trying to write a pick to the sheet";
            logger.error(msg, e);
            return Responses.publicMsg(msg);
        }

        String maybeError = "";
        try {
            Rotobot.draftJsonDAO.setDraft(draftJson);
        } catch (Exception e) {
            String msg = " -- Error while trying to write processed preloads to disk. but the sheet was edited. ping hyphenated";
            logger.error(msg, e);
            maybeError = msg;
        }

        String sheetLink = "[sheet](<" + Rotobot.formatSheetUrl(draft.sheetId) + ">)";

        String suffix = "";
        if(!StringUtils.isBlank(playerIdToPing)) {
            suffix = " (next up: <@" + playerIdToPing + ">)";
        } else if (stillPickersTurn) {
            suffix = " (still their turn)";
        } else if (draft.pickedCards.size() == draftSize) {
            suffix = "\nThe draft is done! \uD83C\uDF89"; // cheer emoji
        }
        if (!Config.PROD) {
            suffix += " (test: you are <@" + pickingPlayer.discordId + ">)";
        }

        String ephemeralMessage = "Done";
        if (!cardsPreloadedInThisPick.isEmpty()) {
            ephemeralMessage = getPreloadMessage(cardsPreloadedInThisPick);
        }

        return Responses.msg(ephemeralMessage,message + suffix + " (" + sheetLink + ")" + maybeError);
    }

    @NotNull
    private static String getPreloadMessage(List<String> preloadedCards) {
        StringBuilder preloadMessage = new StringBuilder();
        if (preloadedCards.size() == 1) {
            String card = preloadedCards.get(0);
            preloadMessage.append("Your preload is now: [" + card + "](" + scryfallUrl(card) + ")");
        } else {
            preloadMessage.append("Your preloads are now:");
            for (String card_i : preloadedCards) {
                preloadMessage.append("\n* [" + card_i + "](" + scryfallUrl(card_i) + ")");
            }
        }
        return preloadMessage.toString();
    }

    private static String cellCoord(int seat, int row) {
        char column = (char)((int)'B' + seat);
        int sheetRow = row + 2; // the 0th row is at "row 2" in the actual spreadsheet
        return String.format("%c%d", column, sheetRow);
    }

    public static String scryfallUrl(String cardname) {
        return "<https://scryfall.com/search?q=!\""
                + URLEncoder.encode(cardname, StandardCharsets.UTF_8)
                + "\">";
    }

    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        if (event.getName().equals(CMD) && event.getFocusedOption().getName().startsWith("card")) {
            autocompleteCard(event);
        }
    }

    public static void autocompleteCard(CommandAutoCompleteInteractionEvent event) {
        String channelId = event.getMessageChannel().getId();
        Draft draft = Rotobot.drafts.get(channelId);
        if (draft == null) {
            event.replyChoices(new Command.Choice("There's no draft in this channel", "There's no draft in this channel")).queue();
            return;
        }

        String value = event.getFocusedOption().getValue();
        if (StringUtils.isBlank(value)) {
            event.replyChoices();
            return;
        }
        String lowerValue = Rotobot.simplifyName(value);
        SortedMap<String, String> cards;

        // try to find cards where the query string is a prefix of their name.
        // if we can't find any, then start chopping letters off the end of the query until we
        // get to a query that gives back some cards.
        int endIdx = lowerValue.length() + 1; // +1 immediately gets minused so we start with the full thing
        String prefix;
        do {
            --endIdx;
            prefix = lowerValue.substring(0, endIdx);
            cards = draft.legalCardsTrie.prefixMap(prefix);
        } while (cards.isEmpty());

        String trimmedChars = lowerValue.substring(endIdx);

        List<String> nameCandidates = new ArrayList<>(25);
        if(trimmedChars.isEmpty()) {
            // we are in the "normal" case, the full query they gave is a prefix of some cards.
            int suggestionCount = 0;
            for (String name : cards.values()) {
                if (StringUtils.isBlank(name)) {
                    logger.warn("Name was unexpectedly blank. given value is \"" + value + "\"");
                    continue;
                }
                nameCandidates.add(name);
                ++suggestionCount;
                if (suggestionCount >= 25) {
                    break;
                }
            }
        } else {
            // they typed something that doesn't match any cards
            MySorensenDice sd = new MySorensenDice(2);
            Map<String, Integer> trimmedProfile = sd.getProfile(trimmedChars);

            int capacity = 200;
            // some cards were prefixed with the first part of the query. rank them.
            PriorityQueue<Pair<Double, String>> queue = new PriorityQueue<> (capacity);
            for(String name : cards.values()) {
                if (name == null) {
                    continue;
                }
                String lowerName = Rotobot.simplifyName(name);

                // e.g. if the search was "lilli veil"
                // and we're looking at the card "liliana of the veil"
                // we trimmed the query to "lil" and now we want to compare
                // "li veil" to "iana of the veil"
                // right now we're using sorensen-dice on the letter bigrams
                String nameSuffix = lowerName.substring(prefix.length());
                Map<String, Integer> suffixProfile = sd.getProfile(nameSuffix);
                double distance = 1 - sd.similarity(trimmedProfile, suffixProfile);
                Pair<Double, String> pair = new ImmutablePair<>(distance, name);
                queue.add(pair);
            }

            for(int i = 0; i < 25; ++i) {
                Pair<Double, String> pair = queue.poll();
                if (pair == null) {
                    break;
                }
                nameCandidates.add(pair.getValue());
            }
        }

        List<Command.Choice> options = new ArrayList<>(25);
        List<String> unpickedCandidates = new ArrayList<>(25);
        for (String name : nameCandidates) {
            if (!draft.pickedCards.contains(Rotobot.simplifyName(name))) {
                unpickedCandidates.add(name);
            }
        }
        if (unpickedCandidates.isEmpty()) {
            // they've all been picked, so draw them all with a fancy unicode X
            // (if someone is struggling to pick a card and it's because the card was already picked and they don't know,
            // this helps them know)
            // why don't we do this all the time? a bunch of X's adds clutter at the times when the player is not actually
            // confused and doesn't care about already-picked cards
            for (String name : nameCandidates) {
                options.add(new Command.Choice("❌" + name, name));
            }
        } else {
            // if they've typed the exact name of a picked card, show that card with the unicode X
            if(draft.pickedCards.contains(lowerValue)) {
                String name = Rotobot.cardsLowerToCaps.get(lowerValue);
                options.add(new Command.Choice("❌" + name, name));
            }
            // and show the unpicked candidates regardless
            for (String name : unpickedCandidates) {
                options.add(new Command.Choice(name, name));
            }
        }
        event.replyChoices(options).queue();
    }
}
