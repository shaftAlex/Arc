package com.shaftalex.arc.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.network.chat.ClickEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public class CaptureCommand implements Command<CommandSourceStack> {
    private static final CaptureCommand CMD = new CaptureCommand();

    public static ArgumentBuilder<CommandSourceStack, ?> register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext) {
        // I honestly don't know what this does exactly, but I know it defines that this subcommand uses 'capture' to
        // branch off from the main /arc command
        LiteralArgumentBuilder<CommandSourceStack> builder = Commands.literal("capture").executes(CMD);

        builder.then(Commands.argument("selector", EntityArgument.entities())
            // choose between bounds or radius
            .then(Commands.literal("radius")
                // okay so to implement AABB.ofSize() we need a different arg tree
                .then(Commands.argument("size", IntegerArgumentType.integer())
                    // that's all we need, so execute if we have it -> handle the radius, get the AABB send to main capture method
                    .executes(ctx -> captureRadius(ctx, null))
                    // then try to require tag and pass it if provided
                    .then(Commands.argument("tag", StringArgumentType.word())
                        .executes(ctx -> captureRadius(ctx, StringArgumentType.getString(ctx, "tag")))
                    )
                )
            )

            .then(Commands.literal("bounds")
                // require a block position, this works like a tree
                .then(Commands.argument("pos1", BlockPosArgument.blockPos())
                    // require another block position
                    .then(Commands.argument("pos2", BlockPosArgument.blockPos())
                        // if we got to this part of the branch and execute the command, it runs the capture method
                        .executes(ctx -> captureBounds(ctx, null))
                        // then try to require tag again, same as above
                        .then(Commands.argument("tag", StringArgumentType.word())
                            .executes(ctx -> captureBounds(ctx, StringArgumentType.getString(ctx, "tag")))
                        )
                    )
                )
            )
        );

        // then return the builder, the register method is called in ArcCommand, which is what *registers* it
        return builder;
    }

    private static int captureRadius(CommandContext<CommandSourceStack> context, String tag) throws CommandSyntaxException {
        // get the radius arg
        int size = IntegerArgumentType.getInteger(context, "size");

        // get the center position from context
        Vec3 center = context.getSource().getPosition();

        // self-explanatory
        AABB area = AABB.ofSize(center, size * 2, size * 2, size * 2);

        // run the capture, passing the source and AABB, but fromSize() instead
        return runCapture(context, area, tag);
    }

    // have to split off the bounds vs radius args
    private static int captureBounds(CommandContext<CommandSourceStack> context, String tag) throws CommandSyntaxException {
        // get ya position args
        BlockPos pos1 = BlockPosArgument.getBlockPos(context, "pos1");
        BlockPos pos2 = BlockPosArgument.getBlockPos(context, "pos2");

        // run the capture, passing the source and AABB
        return runCapture(context, AABB.encapsulatingFullBlocks(pos1, pos2), tag);
    }

    private static final int MAX_CHUNK_LENGTH = 60000;

    // this used to be the entire command, but it now gets passed the CommandSourceStack and AABB and does the rest
    // don't need to grab the source anymore, it's passed to us, if we need context for something else I might have to change it back
    // but for now, this keeps the scope of this method smaller, since it doesn't need the entire context, just the source and the area
    // update: we're passing full context now bc I'm lazy and don't want to select the entities matching our selector before this step
    private static int runCapture(CommandContext<CommandSourceStack> context, AABB area, String tag) throws CommandSyntaxException {
        // grab source from context
        CommandSourceStack source = context.getSource();

        // first get the entities matching the provided target selector
        // I don't like this syntax I don't understand what <? extends Entity> means is ? a generic or something?
        Collection<? extends Entity> selected = EntityArgument.getEntities(context, "selector");

        // we use getEntitiesOfClass because it lets us exclude players, unlike getEntities()
        // to do that, we get the class Entity itself, before we care about players. then provide our AABB area
        // the tricky part was the out var (c# words) we want to return entity, of type Entity, where entity is not of the type Player
        // update: this has changed. now it looks through our selected entities, filtering out players, allowing only ones in our bounds
        List<Entity> entities = selected.stream()
                .filter(e -> !(e instanceof Player))
                .filter(e -> area.contains(e.getX(), e.getY(), e.getZ()))
                .collect(Collectors.toList());

        // check if no entities found, return
        if (entities.isEmpty()) {
            source.sendSuccess(() -> Component.literal("No entities found").withStyle(s -> s.withColor(ChatFormatting.RED)), false);
            return 0;
        }

        // list of strings for chunks
        List<String> chunks = new ArrayList<>();

        // string builder for current chunk
        StringBuilder current = new StringBuilder();

        // for each entity in entities, easy enough
        for (Entity entity : entities) {
            // https://docs.neoforged.net/docs/concepts/registries/ for more info
            ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());

            // https://docs.neoforged.net/docs/datastorage/nbt/ for more info on this
            CompoundTag nbt = new CompoundTag();

            // then we take the entity and tell it to save to our CompoundTag
            entity.save(nbt);

            // here we can remove other fields, just position and UUID for now
            nbt.remove("Pos");
            nbt.remove("UUID");

            // if user provided a tag override
            if (tag != null) {
                // try to find the tags on the entity
                ListTag tags = nbt.contains("Tags", Tag.TAG_LIST)
                    ? nbt.getList("Tags", Tag.TAG_STRING) // if it has tags, get them
                    : new ListTag(); // otherwise make a new empty tag list

                boolean hasTag = false;

                // check each tag on the entity, if the entity already has this tag, abort
                for (int i = 0; i < tags.size(); i++) {
                    // if the entity already has this tag, mark it
                    if (tags.getString(i).equals(tag)) hasTag = true;
                }

                // if it doesn't have the tag
                if (!hasTag) {
                    // add it and save it back to the nbt we're using
                    tags.add(StringTag.valueOf(tag));
                    nbt.put("Tags", tags);
                }
            }

            // I don't like how you build strings in java, is there a way to do this like $"blah blah {foo} blah {bar}"?
            // %s means it's a string leave it as is
            // %.2f means to leave just the last 2 digits after the decimal, and it's a float (ty google)
            String line = String.format("summon %s %.2f %.2f %.2f %s",
                    id, entity.getX(), entity.getY(), entity.getZ(), nbt);

            // get the projected size of the chunk if we were to add this line
            int projected = current.length() + line.length();

            // if projected is greater than our max chunk size, move the current string builder into the chunks list, and clear the string builder
            if (projected > MAX_CHUNK_LENGTH) {
                chunks.add(current.toString());
                current.setLength(0);
            }

            // if it's not the first line, add a line break, then append the line
            if (!current.isEmpty()) current.append("\n");

            // put the line into the current string builder
            current.append(line);
        }

        // then, if the last entity was in the middle of a chunk, move it to the chunk list as well
        if (!current.isEmpty()) chunks.add(current.toString());

        // title for chunk of messages
        source.sendSuccess(() -> Component.literal("Captured " + entities.size() + " entities:").withStyle(s -> s.withBold(false).withColor(ChatFormatting.DARK_AQUA)), false);

        // iterate through our chunks
        for (int i = 0; i < chunks.size(); i++) {
            // get the chunk at this index
            String chunk = chunks.get(i);
            // format a label in case there's multiple parts
            String label = "[Copy " + (i + 1) + "/" + chunks.size() + "]";

            // this message prints a message to click, that copies the summon string to your clipboard
            // https://docs.neoforged.net/docs/1.20.4/resources/client/i18n/ for info on formatting
            ClickEvent click = new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, chunk);
            HoverEvent hover = new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Click to copy!"));
            source.sendSuccess(() -> Component.literal(label)
                    .withStyle(s -> s.withClickEvent(click).withBold(true).withColor(ChatFormatting.YELLOW).withHoverEvent(hover)),false);
        }

        // return something useful
        return entities.size();
    }

    // I think this runs if there's basically no args, like if they run just /arc capture
    @Override
    public int run(CommandContext<CommandSourceStack> context) {
        // which means, we can send a usage message, if I grab the source again
        CommandSourceStack source = context.getSource();

        // oh! now I get it, source means the SOURCE of the command aka the player that executed it
        // there are other types of messages we can send but this works for now
        source.sendSuccess(() -> Component.literal("/arc capture radius <size>\n/arc capture bounds <pos1> <pos2>").withStyle(s -> s.withColor(ChatFormatting.DARK_AQUA)), false);

        // the weird () -> pattern is a supplier, we're supplying the sendSuccess method with a literal from the
        // minecraft chat components class I guess. but why do we do the () -> part? just how the syntax works?
        // pretty sure it's similar to the s -> s.withColor() thingy but not sure
        return 1;
    }
}
