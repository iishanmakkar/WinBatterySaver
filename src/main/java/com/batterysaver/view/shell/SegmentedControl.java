package com.batterysaver.view.shell;

import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;

import java.util.List;

/**
 * macOS-style segmented control (mutually exclusive options). Backed by
 * ToggleButtons in one ToggleGroup so keyboard + a11y behavior comes free.
 */
public class SegmentedControl extends HBox {

    private final ObservableList<String> options = FXCollections.observableArrayList();
    private final ToggleGroup group = new ToggleGroup();
    private final ObjectProperty<String> value = new SimpleObjectProperty<>(null);

    public SegmentedControl() {
        getStyleClass().add("segmented");
        setSpacing(2);
        group.selectedToggleProperty().addListener((o, old, t) -> {
            value.set(t == null ? null : (String) t.getUserData());
        });
        value.addListener((o, old, selected) -> group.selectToggle(group.getToggles().stream()
                .filter(toggle -> java.util.Objects.equals(toggle.getUserData(), selected))
                .findFirst().orElse(null)));
        options.addListener((javafx.collections.ListChangeListener<String>) c -> rebuild());
    }

    public SegmentedControl(String... items) {
        this();
        setOptions(List.of(items));
    }

    public void setOptions(List<String> items) {
        options.setAll(items);
    }

    public ObservableList<String> getOptions() { return options; }

    public final String getValue() { return value.get(); }
    public final void setValue(String v) { value.set(v); }
    public final ObjectProperty<String> valueProperty() { return value; }

    private void rebuild() {
        String selected = value.get();
        group.getToggles().clear();
        getChildren().clear();
        for (String opt : options) {
            ToggleButton b = new ToggleButton(opt);
            b.getStyleClass().add("segment");
            b.setToggleGroup(group);
            b.setUserData(opt);
            getChildren().add(b);
        }
        select(selected);
    }

    /** Select by value without emitting a redundant change (still updates visuals). */
    public void select(String v) {
        value.set(options.contains(v) ? v : null);
    }
}
