package dev.toolkit.client.item;

import dev.toolkit.client.I18n;
import dev.toolkit.client.RowListWidget;
import dev.toolkit.client.UiColors;
import dev.toolkit.core.item.ItemEdit;
import dev.toolkit.core.item.PresetStore;
import dev.toolkit.core.item.SlotRef;
import dev.toolkit.core.item.Snbt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The item workshop: one screen that edits the stack in a slot as a form, as a
 * validated SNBT tree, or as a named preset.
 *
 * <p>It is deliberately a real {@link Screen} rather than a second editor inside
 * the tree: the three views are focused surfaces over the same {@link ItemEdit}.
 * Every write goes through {@link ItemTargets}, so the saved-form label, the
 * read-only refusal and the remote-server boundary are the toolkit's existing
 * ones, not a parallel claim.
 *
 * <p>What the panel states, in this order: the slot being edited, whether it is
 * the integrated-server slot or a client mirror, whether the world is noSave,
 * and — after every write — the reused {@code toolkit.persist.*} line that says
 * whether the edit is in the saved form, runtime-only, or has no save anchor.
 */
public final class ItemWorkshopScreen extends Screen {

    private enum View { FIELDS, NBT, PRESETS }

    private static final int HEADER = 40;
    private static final int ROW = 30;
    private static final int BAR = 18;
    private static final int LIST_HEIGHT = 88;

    private final SlotRef target;
    private final View view;
    private final Screen returnTo;
    private ItemEdit edit;
    private ItemTargets.Resolution resolution;

    private List<ItemEdit.Problem> problems = List.of();
    private String status = I18n.s("toolkit.item.status.ready");
    private int statusColor = UiColors.NEUTRAL;
    private String persistLine = I18n.s("toolkit.item.persist.none");
    private String savedFormLine = I18n.s("toolkit.author.savedform.none");
    private int scroll;
    private int contentHeight;

    private EditBox itemId;
    private EditBox count;
    private EditBox name;
    private EditBox lore;
    private EditBox damage;
    private EditBox enchantEntry;
    private EditBox attributeEntry;
    private Button unbreakable;
    private Button addEnchantButton;
    private Button removeEnchantButton;
    private Button addAttributeButton;
    private Button removeAttributeButton;
    private Button applyButton;
    private Button giveButton;
    private Button duplicateButton;
    private Button deleteButton;
    private Button saveNowButton;
    private Button reloadButton;
    private RowListWidget enchantList;
    private RowListWidget attributeList;
    private String selectedEnchant;
    private int selectedAttribute = -1;

    private EditBox nbtText;
    private EditBox nbtPath;
    private EditBox nbtValue;
    private RowListWidget nbtList;
    private Button validateButton;
    private Button applyNbtButton;
    private Button setPathButton;
    private Button removePathButton;
    private String selectedPath;

    private EditBox presetName;
    private RowListWidget presetList;
    private Button savePresetButton;
    private Button refreshPresetsButton;
    private Button applyPresetButton;
    private Button deletePresetButton;
    private PresetStore.Listing selectedPreset;

    public ItemWorkshopScreen(SlotRef target) {
        this(target, View.FIELDS, null, null);
    }

    public ItemWorkshopScreen(SlotRef target, View view, ItemEdit carried) {
        this(target, view, carried, null);
    }

    /**
     * @param returnTo the container screen to restore on close, so opening the
     *                 workshop from an inventory does not leave the menu open
     *                 with no screen (and the slot indices stay valid)
     */
    public ItemWorkshopScreen(SlotRef target, View view, ItemEdit carried, Screen returnTo) {
        super(I18n.c("toolkit.item.title"));
        this.target = target;
        this.view = view;
        this.edit = carried;
        this.returnTo = returnTo;
    }

    /** Evidence hook: open a specific view for a slot without a click. */
    public static void open(Minecraft mc, SlotRef target, String viewName) {
        View chosen = switch (viewName == null ? "" : viewName) {
            case "nbt" -> View.NBT;
            case "presets" -> View.PRESETS;
            default -> View.FIELDS;
        };
        mc.gui.setScreen(new ItemWorkshopScreen(target, chosen, null));
    }

    /** Opens the fields view and restores {@code returnTo} when the screen closes. */
    public static ItemWorkshopScreen fromInventory(SlotRef target, Screen returnTo) {
        return new ItemWorkshopScreen(target, View.FIELDS, null, returnTo);
    }

    @Override
    protected void init() {
        this.resolution = ItemTargets.resolve(this.minecraft, this.target);
        if (this.edit == null) {
            this.edit = ItemStacks.read(this.resolution.stack());
        }
        this.scroll = 0;
        int x = 10;
        for (View candidate : View.values()) {
            this.addRenderableWidget(Button.builder(tabComponent(candidate),
                    b -> switchView(candidate)).bounds(x, 6, 76, 18).build());
            x += 80;
        }
        switch (this.view) {
            case FIELDS -> initFields();
            case NBT -> initNbt();
            case PRESETS -> initPresets();
        }
        syncLists();
        layout();
    }

    private Component tabComponent(View candidate) {
        return I18n.c(switch (candidate) {
            case FIELDS -> "toolkit.item.tab.fields";
            case NBT -> "toolkit.item.tab.nbt";
            case PRESETS -> "toolkit.item.tab.presets";
        });
    }

    private <T extends AbstractWidget> T add(T widget) {
        this.addRenderableWidget(widget);
        return widget;
    }

    private void switchView(View next) {
        readBoxes();
        this.minecraft.gui.setScreen(new ItemWorkshopScreen(this.target, next,
                this.edit.copy(), this.returnTo));
    }

    // ------------------------------------------------------------------ fields

    private void initFields() {
        this.problems = this.edit.validate();
        this.itemId = add(new EditBox(this.font, 0, 0, 120, BAR, I18n.c("toolkit.item.hint.item")));
        this.itemId.setMaxLength(160);
        this.itemId.setValue(this.edit.itemId() == null ? "" : this.edit.itemId());
        this.itemId.setCursorPosition(0);
        this.count = add(new EditBox(this.font, 0, 0, 50, BAR, I18n.c("toolkit.item.hint.count")));
        this.count.setMaxLength(3);
        this.count.setValue(Integer.toString(this.edit.count()));
        this.name = add(new EditBox(this.font, 0, 0, 120, BAR, I18n.c("toolkit.item.hint.name")));
        this.name.setMaxLength(ItemEdit.MAX_NAME);
        this.name.setValue(this.edit.customName());
        this.lore = add(new EditBox(this.font, 0, 0, 120, BAR, I18n.c("toolkit.item.hint.lore")));
        this.lore.setMaxLength(2048);
        this.lore.setValue(this.edit.loreText());
        this.damage = add(new EditBox(this.font, 0, 0, 50, BAR, I18n.c("toolkit.item.hint.damage")));
        this.damage.setMaxLength(10);
        this.damage.setValue(Integer.toString(this.edit.damage()));
        this.unbreakable = add(Button.builder(unbreakableLabel(), b -> toggleUnbreakable())
                .bounds(0, 0, 120, BAR).build());
        this.enchantEntry = add(new EditBox(this.font, 0, 0, 120, BAR,
                I18n.c("toolkit.item.hint.enchant")));
        this.enchantEntry.setMaxLength(160);
        this.attributeEntry = add(new EditBox(this.font, 0, 0, 120, BAR,
                I18n.c("toolkit.item.hint.attribute")));
        this.attributeEntry.setMaxLength(200);
        this.enchantList = add(new RowListWidget(0, 0, 120, LIST_HEIGHT, this.font));
        this.enchantList.setOnSelect(row -> {
            if (row.payload() instanceof String id) {
                this.selectedEnchant = id;
            }
        });
        this.attributeList = add(new RowListWidget(0, 0, 120, LIST_HEIGHT, this.font));
        this.attributeList.setOnSelect(row -> {
            if (row.payload() instanceof Integer index) {
                this.selectedAttribute = index;
                this.attributeEntry.setValue(this.edit.attributes().get(index).display());
            }
        });
        this.addEnchantButton = add(Button.builder(I18n.c("toolkit.item.button.addEnchant"),
                b -> addEnchantment()).bounds(0, 0, 60, BAR).build());
        this.removeEnchantButton = add(Button.builder(I18n.c("toolkit.item.button.removeEnchant"),
                b -> removeEnchantment()).bounds(0, 0, 70, BAR).build());
        this.addAttributeButton = add(Button.builder(I18n.c("toolkit.item.button.addAttribute"),
                b -> addAttribute()).bounds(0, 0, 60, BAR).build());
        this.removeAttributeButton = add(Button.builder(I18n.c("toolkit.item.button.removeAttribute"),
                b -> removeAttribute()).bounds(0, 0, 70, BAR).build());
        this.applyButton = add(Button.builder(I18n.c("toolkit.item.button.apply"),
                b -> applyFields()).bounds(0, 0, 80, BAR).build());
        this.giveButton = add(Button.builder(I18n.c("toolkit.item.button.give"),
                b -> give()).bounds(0, 0, 70, BAR).build());
        this.duplicateButton = add(Button.builder(I18n.c("toolkit.item.button.duplicate"),
                b -> duplicate()).bounds(0, 0, 80, BAR).build());
        this.deleteButton = add(Button.builder(I18n.c("toolkit.item.button.delete"),
                b -> delete()).bounds(0, 0, 70, BAR).build());
        this.saveNowButton = add(Button.builder(I18n.c("toolkit.item.button.saveNow"),
                b -> saveNow()).bounds(0, 0, 90, BAR).build());
        this.reloadButton = add(Button.builder(I18n.c("toolkit.item.button.reload"),
                b -> reload()).bounds(0, 0, 90, BAR).build());
    }

    private Component unbreakableLabel() {
        return I18n.c(this.edit.unbreakable() ? "toolkit.item.unbreakable.on"
                : "toolkit.item.unbreakable.off");
    }

    private void toggleUnbreakable() {
        readBoxes();
        this.edit.setUnbreakable(!this.edit.unbreakable());
        this.unbreakable.setMessage(unbreakableLabel());
        this.status = I18n.s(this.edit.unbreakable() ? "toolkit.item.unbreakable.on"
                : "toolkit.item.unbreakable.off");
        this.statusColor = UiColors.NEUTRAL;
    }

    // --------------------------------------------------------------------- NBT

    private void initNbt() {
        this.nbtText = add(new EditBox(this.font, 0, 0, 120, BAR, I18n.c("toolkit.item.hint.nbt")));
        this.nbtText.setMaxLength(Snbt.MAX_TEXT);
        this.nbtText.setValue(this.edit.customNbt());
        this.validateButton = add(Button.builder(I18n.c("toolkit.item.button.validate"),
                b -> validateNbt()).bounds(0, 0, 80, BAR).build());
        this.applyNbtButton = add(Button.builder(I18n.c("toolkit.item.button.applyNbt"),
                b -> applyNbt()).bounds(0, 0, 90, BAR).build());
        this.nbtList = add(new RowListWidget(0, 0, 120, LIST_HEIGHT, this.font));
        this.nbtList.setOnSelect(row -> {
            if (row.payload() instanceof String path) {
                this.selectedPath = path;
                this.nbtPath.setValue(path);
                try {
                    Snbt.Value value = Snbt.get(Snbt.parseCompound(this.edit.customNbt()), path);
                    this.nbtValue.setValue(value == null ? "" : Snbt.render(value));
                } catch (Snbt.ParseException bad) {
                    this.nbtValue.setValue("");
                }
            }
        });
        this.nbtPath = add(new EditBox(this.font, 0, 0, 120, BAR,
                I18n.c("toolkit.item.hint.nbtPath")));
        this.nbtPath.setMaxLength(512);
        this.nbtValue = add(new EditBox(this.font, 0, 0, 120, BAR,
                I18n.c("toolkit.item.hint.nbtValue")));
        this.nbtValue.setMaxLength(4096);
        this.setPathButton = add(Button.builder(I18n.c("toolkit.item.button.setPath"),
                b -> setPath()).bounds(0, 0, 70, BAR).build());
        this.removePathButton = add(Button.builder(I18n.c("toolkit.item.button.removePath"),
                b -> removePath()).bounds(0, 0, 80, BAR).build());
    }

    private void validateNbt() {
        readBoxes();
        String error = Snbt.check(this.edit.customNbt());
        if (error.isEmpty()) {
            this.status = I18n.s("toolkit.item.nbt.valid");
            this.statusColor = UiColors.OK;
        } else {
            this.status = I18n.s("toolkit.item.nbt.invalid", error);
            this.statusColor = UiColors.LOCK;
        }
        syncLists();
    }

    private void applyNbt() {
        readBoxes();
        this.edit.setCustomNbt(this.nbtText.getValue());
        applyEdit("nbt");
    }

    private void setPath() {
        try {
            Snbt.Compound root = Snbt.parseCompound(this.edit.customNbt());
            Snbt.Value value = Snbt.parse(this.nbtValue.getValue());
            Snbt.Compound next = Snbt.set(root, this.nbtPath.getValue().trim(), value);
            this.edit.setCustomNbt(Snbt.render(next));
            this.nbtText.setValue(this.edit.customNbt());
            this.status = I18n.s("toolkit.item.nbt.pathSet", this.nbtPath.getValue().trim());
            this.statusColor = UiColors.OK;
            syncLists();
        } catch (Snbt.ParseException bad) {
            this.status = I18n.s("toolkit.item.nbt.invalid", bad.getMessage());
            this.statusColor = UiColors.LOCK;
        }
    }

    private void removePath() {
        try {
            Snbt.Compound root = Snbt.parseCompound(this.edit.customNbt());
            Snbt.Compound next = Snbt.remove(root, this.nbtPath.getValue().trim());
            this.edit.setCustomNbt(Snbt.render(next));
            this.nbtText.setValue(this.edit.customNbt());
            this.status = I18n.s("toolkit.item.nbt.pathRemoved", this.nbtPath.getValue().trim());
            this.statusColor = UiColors.OK;
            syncLists();
        } catch (Snbt.ParseException bad) {
            this.status = I18n.s("toolkit.item.nbt.invalid", bad.getMessage());
            this.statusColor = UiColors.LOCK;
        }
    }

    // ----------------------------------------------------------------- presets

    private void initPresets() {
        this.presetName = add(new EditBox(this.font, 0, 0, 120, BAR,
                I18n.c("toolkit.item.hint.presetName")));
        this.presetName.setMaxLength(PresetStore.MAX_NAME);
        this.presetName.setValue(this.edit.itemId() == null ? "" : this.edit.itemId());
        this.savePresetButton = add(Button.builder(I18n.c("toolkit.item.button.savePreset"),
                b -> savePreset()).bounds(0, 0, 100, BAR).build());
        this.refreshPresetsButton = add(Button.builder(I18n.c("toolkit.item.button.refresh"),
                b -> refreshPresets()).bounds(0, 0, 80, BAR).build());
        this.presetList = add(new RowListWidget(0, 0, 120, LIST_HEIGHT, this.font));
        this.presetList.setOnSelect(row -> {
            if (row.payload() instanceof PresetStore.Listing listing) {
                this.selectedPreset = listing;
            }
        });
        this.presetList.setOnActivate(row -> {
            if (row.payload() instanceof PresetStore.Listing) {
                applyPreset();
            }
        });
        this.applyPresetButton = add(Button.builder(I18n.c("toolkit.item.button.applyPreset"),
                b -> applyPreset()).bounds(0, 0, 90, BAR).build());
        this.deletePresetButton = add(Button.builder(I18n.c("toolkit.item.button.deletePreset"),
                b -> deletePreset()).bounds(0, 0, 90, BAR).build());
        refreshPresets();
    }

    private PresetStore store() {
        Minecraft mc = this.minecraft;
        Path directory;
        if (mc.getSingleplayerServer() != null) {
            directory = mc.getSingleplayerServer().getWorldPath(
                            net.minecraft.world.level.storage.LevelResource.ROOT)
                    .resolve("toolkit").resolve("presets");
        } else {
            directory = mc.gameDirectory.toPath().resolve("toolkit").resolve("presets");
        }
        return new PresetStore(directory);
    }

    private void refreshPresets() {
        if (this.presetList == null) {
            return;
        }
        List<RowListWidget.Row> rows = new ArrayList<>();
        for (PresetStore.Listing listing : store().list()) {
            String label = listing.name() + "  (" + listing.file() + ")"
                    + (listing.valid() ? "" : "  [x]");
            rows.add(new RowListWidget.Row(label, listing, 0, false));
        }
        this.presetList.setRows(rows);
    }

    private void savePreset() {
        readBoxes();
        String name = this.presetName.getValue().trim();
        PresetStore store = store();
        List<ItemEdit.Problem> saved = store.save(name, this.edit);
        if (saved.isEmpty()) {
            this.status = I18n.s("toolkit.item.preset.saved", name, store.directory().toString());
            this.statusColor = UiColors.OK;
        } else {
            this.status = translate(saved);
            this.statusColor = UiColors.LOCK;
        }
        refreshPresets();
    }

    private void applyPreset() {
        if (this.selectedPreset == null) {
            this.status = I18n.s("toolkit.item.preset.selectFirst");
            this.statusColor = UiColors.WARN;
            return;
        }
        PresetStore.Loaded loaded = store().load(this.selectedPreset.file());
        if (!loaded.ok()) {
            this.status = translate(loaded.problems());
            this.statusColor = UiColors.LOCK;
            return;
        }
        ItemTargets.Outcome outcome = ItemTargets.write(this.minecraft, this.resolution,
                loaded.edit());
        this.problems = outcome.problems();
        if (!outcome.ok()) {
            this.status = translate(outcome.problems());
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.persistLine = outcome.persistenceLine();
        this.savedFormLine = I18n.s("toolkit.author.savedform", outcome.savedKind(),
                outcome.savedLeaves());
        this.minecraft.gui.setScreen(new ItemWorkshopScreen(this.target, View.FIELDS,
                loaded.edit().copy(), this.returnTo));
    }

    private void deletePreset() {
        if (this.selectedPreset == null) {
            this.status = I18n.s("toolkit.item.preset.selectFirst");
            this.statusColor = UiColors.WARN;
            return;
        }
        List<ItemEdit.Problem> deleted = store().delete(this.selectedPreset.file());
        this.status = deleted.isEmpty()
                ? I18n.s("toolkit.item.preset.deleted", this.selectedPreset.name())
                : translate(deleted);
        this.statusColor = deleted.isEmpty() ? UiColors.OK : UiColors.LOCK;
        this.selectedPreset = null;
        refreshPresets();
    }

    // ------------------------------------------------------------------ layout

    private void layout() {
        int left = 10;
        int avail = this.width - 20;
        int top = HEADER + 4 - this.scroll;
        switch (this.view) {
            case FIELDS -> {
                place(this.itemId, left, y(top, 0), Math.max(80, avail - 100), BAR);
                place(this.count, this.width - 90, y(top, 0), 80, BAR);
                place(this.name, left, y(top, 1), avail, BAR);
                place(this.lore, left, y(top, 2), avail, BAR);
                place(this.damage, left, y(top, 3), 70, BAR);
                place(this.unbreakable, left + 76, y(top, 3), 130, BAR);
                place(this.applyButton, left + 212, y(top, 3), 80, BAR);
                place(this.enchantEntry, left, y(top, 4), Math.max(80, avail - 150), BAR);
                place(this.addEnchantButton, left + avail - 146, y(top, 4), 60, BAR);
                place(this.removeEnchantButton, this.width - 80, y(top, 4), 70, BAR);
                place(this.enchantList, left, y(top, 5), avail, LIST_HEIGHT);
                place(this.attributeEntry, left, y(top, 7), Math.max(80, avail - 150), BAR);
                place(this.addAttributeButton, left + avail - 146, y(top, 7), 60, BAR);
                place(this.removeAttributeButton, this.width - 80, y(top, 7), 70, BAR);
                place(this.attributeList, left, y(top, 8), avail, LIST_HEIGHT);
                place(this.giveButton, left, y(top, 10), 70, BAR);
                place(this.duplicateButton, left + 76, y(top, 10), 80, BAR);
                place(this.deleteButton, left + 162, y(top, 10), 70, BAR);
                place(this.saveNowButton, left + 238, y(top, 10), 90, BAR);
                place(this.reloadButton, left + 334, y(top, 10), 90, BAR);
                this.contentHeight = 11 * ROW + LIST_HEIGHT * 2 + 40;
            }
            case NBT -> {
                place(this.nbtText, left, y(top, 0), avail, BAR);
                place(this.validateButton, left, y(top, 1), 80, BAR);
                place(this.applyNbtButton, left + 86, y(top, 1), 90, BAR);
                place(this.nbtList, left, y(top, 2), avail, LIST_HEIGHT);
                place(this.nbtPath, left, y(top, 5), avail, BAR);
                place(this.nbtValue, left, y(top, 6), avail, BAR);
                place(this.setPathButton, left, y(top, 7), 70, BAR);
                place(this.removePathButton, left + 76, y(top, 7), 80, BAR);
                this.contentHeight = 8 * ROW + LIST_HEIGHT;
            }
            case PRESETS -> {
                place(this.presetName, left, y(top, 0), Math.max(80, avail - 190), BAR);
                place(this.savePresetButton, left + avail - 186, y(top, 0), 100, BAR);
                place(this.refreshPresetsButton, left + avail - 82, y(top, 0), 80, BAR);
                place(this.presetList, left, y(top, 1), avail, LIST_HEIGHT);
                place(this.applyPresetButton, left, y(top, 5), 90, BAR);
                place(this.deletePresetButton, left + 96, y(top, 5), 90, BAR);
                this.contentHeight = 6 * ROW + LIST_HEIGHT;
            }
            default -> {
            }
        }
    }

    private static int y(int top, int row) {
        return top + row * ROW;
    }

    private static void place(AbstractWidget widget, int x, int y, int width, int height) {
        widget.setX(x);
        widget.setY(y);
        widget.setWidth(width);
        widget.setHeight(height);
    }

    private int viewportBottom() {
        return this.height - 34;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        // Let a list scroll itself first; the screen scroll only takes over when
        // the pointer is not over a list.
        for (AbstractWidget list : new AbstractWidget[]{this.enchantList,
                this.attributeList, this.nbtList, this.presetList}) {
            if (list != null && list.isMouseOver(mouseX, mouseY)
                    && list.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
                return true;
            }
        }
        int maxScroll = Math.max(0, this.contentHeight - (viewportBottom() - HEADER));
        this.scroll = Math.max(0, Math.min(maxScroll,
                this.scroll - (int) Math.signum(scrollY) * 24));
        layout();
        return true;
    }

    // ------------------------------------------------------------------- write

    private void readBoxes() {
        if (this.view == View.FIELDS && this.itemId != null) {
            this.edit.setItemId(this.itemId.getValue());
            this.edit.setCount(parseInt(this.count.getValue(), this.edit.count()));
            this.edit.setCustomName(this.name.getValue());
            this.edit.setLoreText(this.lore.getValue());
            this.edit.setDamage(parseInt(this.damage.getValue(), this.edit.damage()));
        }
        if (this.view == View.NBT && this.nbtText != null) {
            this.edit.setCustomNbt(this.nbtText.getValue());
        }
    }

    private static int parseInt(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (RuntimeException bad) {
            return Integer.MIN_VALUE;
        }
    }

    private void applyFields() {
        readBoxes();
        applyEdit("fields");
    }

    private void applyEdit(String route) {
        ItemTargets.Outcome outcome = ItemTargets.write(this.minecraft, this.resolution, this.edit);
        this.problems = outcome.problems();
        if (!outcome.ok()) {
            this.status = translate(outcome.problems());
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.persistLine = outcome.persistenceLine();
        this.savedFormLine = I18n.s("toolkit.author.savedform", outcome.savedKind(),
                outcome.savedLeaves());
        this.status = I18n.s("toolkit.item.status.written", I18n.s("toolkit.item.route." + route));
        this.statusColor = UiColors.OK;
        this.resolution = ItemTargets.resolve(this.minecraft, this.target);
        this.edit = ItemStacks.read(this.resolution.stack());
        syncLists();
        fillBoxes();
    }

    private void give() {
        readBoxes();
        showOutcome(ItemTargets.give(this.minecraft, this.edit), "give");
    }

    private void duplicate() {
        readBoxes();
        showOutcome(ItemTargets.duplicate(this.minecraft, this.resolution), "duplicate");
    }

    private void delete() {
        showOutcome(ItemTargets.delete(this.minecraft, this.resolution), "delete");
    }

    private void saveNow() {
        boolean saved = ItemTargets.saveNow(this.minecraft);
        this.status = I18n.s(saved ? "toolkit.item.status.saved" : "toolkit.item.status.noServer");
        this.statusColor = saved ? UiColors.OK : UiColors.WARN;
    }

    private void reload() {
        this.minecraft.gui.setScreen(new ItemWorkshopScreen(this.target, this.view, null,
                this.returnTo));
    }

    private void showOutcome(ItemTargets.Outcome outcome, String code) {
        this.problems = outcome.problems();
        if (!outcome.ok()) {
            this.status = translate(outcome.problems());
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.persistLine = outcome.persistenceLine();
        this.savedFormLine = I18n.s("toolkit.author.savedform", outcome.savedKind(),
                outcome.savedLeaves());
        this.status = I18n.s("toolkit.item.status.op", I18n.s("toolkit.item.op." + code));
        this.statusColor = UiColors.OK;
    }

    // ---------------------------------------------------------------- entries

    private void addEnchantment() {
        readBoxes();
        String[] parts = this.enchantEntry.getValue().trim().split("[ ,]+");
        if (parts.length != 2) {
            this.status = I18n.s("toolkit.item.entry.enchant");
            this.statusColor = UiColors.LOCK;
            return;
        }
        try {
            int level = Integer.parseInt(parts[1]);
            this.edit.setEnchantment(parts[0], level);
            this.enchantEntry.setValue("");
            this.status = I18n.s("toolkit.item.entry.added", parts[0] + " " + level);
            this.statusColor = UiColors.OK;
        } catch (NumberFormatException bad) {
            this.status = I18n.s("toolkit.item.entry.enchant");
            this.statusColor = UiColors.LOCK;
        }
        syncLists();
    }

    private void removeEnchantment() {
        if (this.selectedEnchant == null) {
            this.status = I18n.s("toolkit.item.entry.selectEnchant");
            this.statusColor = UiColors.WARN;
            return;
        }
        this.edit.setEnchantment(this.selectedEnchant, 0);
        this.selectedEnchant = null;
        this.status = I18n.s("toolkit.item.entry.removed");
        this.statusColor = UiColors.OK;
        syncLists();
    }

    private void addAttribute() {
        readBoxes();
        String[] parts = this.attributeEntry.getValue().trim().split("[ ,]+");
        if (parts.length != 4) {
            this.status = I18n.s("toolkit.item.entry.attribute");
            this.statusColor = UiColors.LOCK;
            return;
        }
        this.edit.addAttribute(new ItemEdit.AttributeLine(parts[0], parts[1], parts[2], parts[3]));
        this.attributeEntry.setValue("");
        this.status = I18n.s("toolkit.item.entry.added", parts[0]);
        this.statusColor = UiColors.OK;
        syncLists();
    }

    private void removeAttribute() {
        if (this.selectedAttribute < 0 || this.selectedAttribute >= this.edit.attributes().size()) {
            this.status = I18n.s("toolkit.item.entry.selectAttribute");
            this.statusColor = UiColors.WARN;
            return;
        }
        List<ItemEdit.AttributeLine> attributes = new ArrayList<>(this.edit.attributes());
        attributes.remove(this.selectedAttribute);
        this.edit.setAttributes(attributes);
        this.selectedAttribute = -1;
        this.status = I18n.s("toolkit.item.entry.removed");
        this.statusColor = UiColors.OK;
        syncLists();
    }

    private void syncLists() {
        if (this.enchantList != null) {
            List<RowListWidget.Row> rows = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : this.edit.enchantments().entrySet()) {
                rows.add(new RowListWidget.Row(entry.getKey() + " " + entry.getValue(),
                        entry.getKey(), 0, false));
            }
            this.enchantList.setRows(rows);
        }
        if (this.attributeList != null) {
            List<RowListWidget.Row> rows = new ArrayList<>();
            List<ItemEdit.AttributeLine> attributes = this.edit.attributes();
            for (int i = 0; i < attributes.size(); i++) {
                rows.add(new RowListWidget.Row(attributes.get(i).display(), i, 0, false));
            }
            this.attributeList.setRows(rows);
        }
        if (this.nbtList != null) {
            try {
                Map<String, String> leaves = Snbt.flatten(Snbt.parseCompound(this.edit.customNbt()));
                List<RowListWidget.Row> rows = new ArrayList<>();
                for (Map.Entry<String, String> entry : leaves.entrySet()) {
                    rows.add(new RowListWidget.Row(entry.getKey() + " = " + entry.getValue(),
                            entry.getKey(), 0, false));
                }
                this.nbtList.setRows(rows);
            } catch (Snbt.ParseException bad) {
                this.nbtList.setRows(List.of(new RowListWidget.Row(
                        I18n.s("toolkit.item.nbt.invalid", bad.getMessage()), null, 0, true)));
            }
        }
    }

    private void fillBoxes() {
        if (this.view != View.FIELDS || this.itemId == null) {
            return;
        }
        this.itemId.setValue(this.edit.itemId() == null ? "" : this.edit.itemId());
        this.itemId.setCursorPosition(0);
        this.count.setValue(Integer.toString(this.edit.count()));
        this.name.setValue(this.edit.customName());
        this.lore.setValue(this.edit.loreText());
        this.damage.setValue(Integer.toString(this.edit.damage()));
        this.unbreakable.setMessage(unbreakableLabel());
    }

    private String translate(List<ItemEdit.Problem> list) {
        List<String> lines = new ArrayList<>();
        for (ItemEdit.Problem problem : list) {
            lines.add(I18n.s(problem.key(), problem.detail() == null ? "" : problem.detail()));
        }
        return String.join("  |  ", lines);
    }

    // ------------------------------------------------------------------ render

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick) {
        graphics.fill(0, 0, this.width, this.height, 0xE8101010);
        graphics.enableScissor(0, HEADER, this.width, viewportBottom());
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        drawLabels(graphics);
        graphics.disableScissor();
        drawHeader(graphics);
        drawFooter(graphics);
    }

    private void drawHeader(GuiGraphicsExtractor graphics) {
        String source = I18n.s("toolkit.item.source." + this.resolution.source());
        String readOnly = this.resolution.noSave() ? "  " + I18n.s("toolkit.item.source.nosave") : "";
        graphics.text(this.font, trim(I18n.s("toolkit.item.header", this.target.key()) + "  "
                + source + readOnly, this.width - 20), 10, 26, UiColors.HEADING);
    }

    private void drawFooter(GuiGraphicsExtractor graphics) {
        int y = viewportBottom() + 2;
        graphics.text(this.font, trim(this.status, this.width - 20), 10, y, this.statusColor);
        y += 11;
        graphics.text(this.font, trim(this.persistLine, this.width - 20), 10, y, UiColors.NEUTRAL);
    }

    private void drawLabels(GuiGraphicsExtractor graphics) {
        int avail = this.width - 20;
        int top = HEADER + 4 - this.scroll;
        switch (this.view) {
            case FIELDS -> {
                label(graphics, "toolkit.item.label.itemid", 10, y(top, 0) - 10);
                label(graphics, "toolkit.item.label.count", this.width - 90, y(top, 0) - 10);
                label(graphics, "toolkit.item.label.name", 10, y(top, 1) - 10);
                label(graphics, "toolkit.item.label.lore", 10, y(top, 2) - 10);
                label(graphics, "toolkit.item.label.damage", 10, y(top, 3) - 10);
                label(graphics, "toolkit.item.label.enchant", 10, y(top, 4) - 10);
                label(graphics, "toolkit.item.label.attribute", 10, y(top, 7) - 10);
                label(graphics, "toolkit.item.label.hotbar", 10, y(top, 10) - 10);
                graphics.text(this.font, trim(this.savedFormLine, avail), 10,
                        y(top, 10) + 22, UiColors.MUTED);
                int line = 0;
                for (ItemEdit.Problem problem : this.problems) {
                    if (line >= 2) {
                        break;
                    }
                    graphics.text(this.font, trim(I18n.s(problem.key(),
                            problem.detail() == null ? "" : problem.detail()), avail), 10,
                            y(top, 10) + 34 + line * 10, UiColors.LOCK);
                    line++;
                }
            }
            case NBT -> {
                label(graphics, "toolkit.item.label.nbt", 10, y(top, 0) - 10);
                label(graphics, "toolkit.item.label.nbtBrowser", 10, y(top, 2) - 10);
                label(graphics, "toolkit.item.label.nbtPath", 10, y(top, 5) - 10);
                label(graphics, "toolkit.item.label.nbtValue", 10, y(top, 6) - 10);
                graphics.text(this.font, trim(I18n.s("toolkit.item.nbt.note"), avail), 10,
                        y(top, 1) - 12, UiColors.MUTED);
            }
            case PRESETS -> {
                label(graphics, "toolkit.item.label.presetName", 10, y(top, 0) - 10);
                label(graphics, "toolkit.item.label.presets", 10, y(top, 1) - 10);
                graphics.text(this.font, trim(I18n.s("toolkit.item.preset.note",
                        store().directory().toString()), avail), 10, y(top, 1) - 22,
                        UiColors.MUTED);
            }
            default -> {
            }
        }
    }

    private void label(GuiGraphicsExtractor graphics, String key, int x, int y) {
        graphics.text(this.font, trim(I18n.s(key), this.width - 20), x, y, UiColors.NEUTRAL);
    }

    private String trim(String text, int width) {
        if (text == null) {
            return "";
        }
        if (this.font.width(text) <= width) {
            return text;
        }
        String ellipsis = "...";
        for (int end = text.length(); end > 0; end--) {
            String candidate = text.substring(0, end) + ellipsis;
            if (this.font.width(candidate) <= width) {
                return candidate;
            }
        }
        return ellipsis;
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(this.returnTo);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /** Evidence hook: the panel lines, for a screenshot/JSON proof. */
    public List<String> panelLinesForEvidence() {
        List<String> lines = new ArrayList<>();
        lines.add(I18n.s("toolkit.item.header", this.target.key()));
        lines.add(this.savedFormLine);
        lines.add(this.persistLine);
        lines.add(this.status);
        return lines;
    }

    /** Evidence hook: apply a model through this screen's own target resolution. */
    public ItemTargets.Outcome applyForEvidence(ItemEdit next) {
        this.edit = next.copy();
        this.resolution = ItemTargets.resolve(this.minecraft, this.target);
        ItemTargets.Outcome outcome = ItemTargets.write(this.minecraft, this.resolution,
                this.edit);
        this.problems = outcome.problems();
        if (outcome.ok()) {
            this.persistLine = outcome.persistenceLine();
            this.savedFormLine = I18n.s("toolkit.author.savedform", outcome.savedKind(),
                    outcome.savedLeaves());
            // Show the applied state on screen, so the evidence screenshot is the
            // result and not the form as it was before the write.
            this.resolution = ItemTargets.resolve(this.minecraft, this.target);
            this.edit = ItemStacks.read(this.resolution.stack());
            syncLists();
            fillBoxes();
        }
        return outcome;
    }

    public String persistLineForEvidence() {
        return this.persistLine;
    }

    public String statusForEvidence() {
        return this.status;
    }

    /** The item editor's current model, for a proof driver. */
    public ItemEdit editForEvidence() {
        readBoxes();
        return this.edit.copy();
    }

    /** The resolved stack, for a proof driver. */
    public ItemStack stackForEvidence() {
        return this.resolution == null ? ItemStack.EMPTY : this.resolution.stack();
    }
}
