package com.batterysaver.view.shell;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.scene.AccessibleRole;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;

/**
 * macOS-style pill switch: 36x20 rounded track with a sliding knob. Click or
 * SPACE/ENTER toggles. The visual state always mirrors {@link #selectedProperty()}
 * so the UI can never show a state the engine is not in.
 */
public class PillSwitch extends StackPane {

    private static final double TRACK_W = 38;
    private static final double TRACK_H = 22;
    private static final double KNOB = 18;

    private final BooleanProperty selected = new SimpleBooleanProperty(false);
    private final Region track = new Region();
    private final Region knob = new Region();
    private final Timeline slide = new Timeline();

    public PillSwitch() {
        this(null);
    }

    public PillSwitch(String accessibleText) {
        getStyleClass().add("pill-switch");
        setAccessibleRole(AccessibleRole.TOGGLE_BUTTON);
        if (accessibleText != null) {
            setAccessibleText(accessibleText);
            Label hidden = new Label(accessibleText);
            hidden.setVisible(false);
            hidden.setManaged(false);
            hidden.setMouseTransparent(true);
        }
        setFocusTraversable(true);
        setPrefSize(TRACK_W, TRACK_H);
        setMinSize(TRACK_W, TRACK_H);
        setMaxSize(TRACK_W, TRACK_H);

        Pane root = new Pane(track, knob);
        track.getStyleClass().add("pill-track");
        track.setPrefSize(TRACK_W, TRACK_H);
        track.setMinSize(TRACK_W, TRACK_H);
        track.setMaxSize(TRACK_W, TRACK_H);
        knob.getStyleClass().add("pill-knob");
        knob.setPrefSize(KNOB, KNOB);
        knob.setMinSize(KNOB, KNOB);
        knob.setMaxSize(KNOB, KNOB);
        knob.setLayoutX(2);
        knob.setLayoutY((TRACK_H - KNOB) / 2.0);
        getChildren().add(root);

        setOnMouseClicked(e -> toggle());
        setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.SPACE || e.getCode() == KeyCode.ENTER) {
                toggle();
                e.consume();
            }
        });

        selected.addListener((o, old, isOn) -> {
            if (isOn) {
                if (!getStyleClass().contains("on")) getStyleClass().add("on");
            } else {
                getStyleClass().remove("on");
            }
            if (slide.getStatus() == Animation.Status.RUNNING) slide.stop();
            slide.getKeyFrames().setAll(
                    new KeyFrame(Duration.ZERO, new KeyValue(knob.layoutXProperty(), knob.getLayoutX())),
                    new KeyFrame(Duration.millis(140),
                            new KeyValue(knob.layoutXProperty(), isOn ? TRACK_W - KNOB - 2 : 2)));
            slide.play();
        });
        knob.setLayoutX(2);
    }

    private void toggle() { setSelected(!isSelected()); }

    public final boolean isSelected() { return selected.get(); }
    public final void setSelected(boolean value) { selected.set(value); }
    public final BooleanProperty selectedProperty() { return selected; }
}