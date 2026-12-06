package com.batterysaver.view.shell;

import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Separator;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * macOS-System-Settings-style sidebar navigation. Pure view: selection is
 * exposed through {@link #selectedIdProperty()} and the owner swaps content.
 */
public class SidebarNav extends VBox {

    public record Item(String id, String label, String iconPath, boolean separatorBefore) {
        public Item(String id, String label, String iconPath) { this(id, label, iconPath, false); }
    }

    private final ObjectProperty<String> selectedId = new SimpleObjectProperty<>(null);
    private final Map<String, Button> rows = new LinkedHashMap<>();

    public SidebarNav(List<Item> items) {
        getStyleClass().add("sidebar");
        setSpacing(2);
        setFillWidth(true);
        for (Item item : items) {
            if (item.separatorBefore()) {
                Separator sep = new Separator();
                sep.getStyleClass().add("sidebar-sep");
                VBox.setMargin(sep, new javafx.geometry.Insets(8, 6, 8, 6));
                getChildren().add(sep);
            }
            Button b = row(item);
            rows.put(item.id(), b);
            getChildren().add(b);
        }
    }

    private Button row(Item item) {
        Button b = new Button();
        b.getStyleClass().add("sidebar-item");
        b.setAccessibleText(item.label());
        b.setUserData(item.id());
        b.setMaxWidth(Double.MAX_VALUE);
        HBox content = new HBox(10, Icons.icon(item.iconPath(), 16), new Label(item.label()));
        content.setAlignment(Pos.CENTER_LEFT);
        content.getStyleClass().add("sidebar-row");
        b.setGraphic(content);
        b.setOnAction(e -> select(item.id()));
        return b;
    }

    /** Select by id; updates the active row and the observable selection. */
    public void select(String id) {
        selectedId.set(id);
        rows.forEach((rowId, b) -> {
            if (rowId.equals(id)) {
                if (!b.getStyleClass().contains("active")) b.getStyleClass().add("active");
            } else {
                b.getStyleClass().remove("active");
            }
        });
    }

    public final String getSelectedId() { return selectedId.get(); }
    public final ObjectProperty<String> selectedIdProperty() { return selectedId; }
}