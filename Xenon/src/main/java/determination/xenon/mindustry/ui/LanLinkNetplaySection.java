/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.mindustry.ui;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXDialogLayout;
import determination.xenon.mindustry.netplay.LanLinkManager;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.AuthResult;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.AuthUser;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.NodeInfo;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.RoomInfo;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.construct.AdvancedListItem;
import determination.xenon.ui.construct.DialogCloseEvent;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// UI section for Xenon's built-in LanLink (`ll.mdtbbs.cn`) relay netplay.
///
/// Extracted from [MindustryNetplayPane] so the netplay workspace stays modular
/// and well within file-length guidelines.
@NotNullByDefault
final class LanLinkNetplaySection extends VBox {

    private final LanLinkManager manager = CommunityServices.lanLink();
    private final Consumer<@Nullable String> launchHandler;
    private final Runnable stateListener = () -> Platform.runLater(this::refreshState);

    private final Label accountLabel = new Label();
    private final JFXButton authButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.login"));
    private final JFXButton refreshButton = FXUtils.newRaisedButton(i18n("button.refresh"));

    private final TextField roomNameField = new TextField();
    private final CheckBox publicRoomCheck = new CheckBox(i18n("xenon.netplay.lanlink.public"));
    private final ComboBox<NodeChoice> nodeBox = new ComboBox<>();
    private final JFXButton hostButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.host"));
    private final JFXButton leaveButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.leave"));

    private final TextField codeField = new TextField();
    private final JFXButton joinButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.join"));
    private final JFXButton copyCodeButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.copy_code"));
    private final JFXButton copyAddrButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.copy_address"));
    private final JFXButton launchButton = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.launch"));

    private final Label statusLabel = new Label();
    private final Label addressLabel = new Label();
    private final Label roomsStatus = new Label();
    private final VBox roomsBox = new VBox(2);
    private final List<JFXButton> roomJoinButtons = new ArrayList<>();
    private final AtomicInteger directoryRefreshSeq = new AtomicInteger();

    /// Creates the LanLink netplay section.
    ///
    /// @param launchHandler callback that launches the selected Mindustry instance
    ///                      targeting an optional `host:port` address
    LanLinkNetplaySection(Consumer<@Nullable String> launchHandler) {
        super(6);
        this.launchHandler = launchHandler;

        Label title = new Label(i18n("xenon.netplay.lanlink.title"));
        title.setStyle("-fx-font-weight: BOLD;");
        Label hint = new Label(i18n("xenon.netplay.lanlink.hint"));
        hint.setWrapText(true);

        authButton.setOnAction(e -> onAuthAction());
        refreshButton.setOnAction(e -> refreshDirectory());
        HBox header = new HBox(8, title, accountLabel, authButton, refreshButton);
        header.setAlignment(Pos.CENTER_LEFT);

        roomNameField.setPromptText(i18n("xenon.netplay.lanlink.room_name.prompt"));
        HBox.setHgrow(roomNameField, Priority.ALWAYS);
        publicRoomCheck.setSelected(true);
        nodeBox.getItems().add(NodeChoice.auto());
        nodeBox.getSelectionModel().selectFirst();
        hostButton.setOnAction(e -> {
            NodeChoice chosen = nodeBox.getSelectionModel().getSelectedItem();
            manager.hostRoom(
                    roomNameField.getText(),
                    publicRoomCheck.isSelected(),
                    chosen == null ? null : chosen.id());
        });
        leaveButton.setOnAction(e -> manager.leave());
        HBox hostRow = new HBox(8, roomNameField, publicRoomCheck, nodeBox, hostButton, leaveButton);
        hostRow.setAlignment(Pos.CENTER_LEFT);

        codeField.setPromptText(i18n("xenon.netplay.lanlink.code.prompt"));
        HBox.setHgrow(codeField, Priority.ALWAYS);
        joinButton.setOnAction(e -> manager.joinRoomByCode(codeField.getText()));
        copyCodeButton.setOnAction(e -> {
            if (!manager.roomCode().isBlank()) {
                FXUtils.copyText(manager.roomCode());
            }
        });
        copyAddrButton.setOnAction(e -> {
            String addr = preferredCopyAddress();
            if (!addr.isBlank()) {
                FXUtils.copyText(addr);
            }
        });
        launchButton.setOnAction(e -> {
            String target = manager.phase() == LanLinkManager.Phase.GUEST_READY
                    ? (!manager.localAddress().isBlank() ? manager.localAddress() : manager.publicAddress())
                    : null;
            launchHandler.accept(target);
        });
        HBox joinRow = new HBox(8, codeField, joinButton, copyCodeButton, copyAddrButton, launchButton);
        joinRow.setAlignment(Pos.CENTER_LEFT);

        statusLabel.setWrapText(true);
        addressLabel.setWrapText(true);
        roomsStatus.setWrapText(true);

        ScrollPane roomScroll = new ScrollPane(roomsBox);
        roomScroll.setFitToWidth(true);
        roomScroll.setPrefHeight(160);
        roomScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        FXUtils.smoothScrolling(roomScroll);

        getChildren().addAll(header, hint, hostRow, joinRow, statusLabel, addressLabel, roomsStatus, roomScroll);
        refreshState();
        refreshDirectory();
    }

    /// Attaches the state listener when mounted in a scene.
    void attach() {
        manager.setStateListener(stateListener);
        refreshState();
    }

    /// Detaches the state listener when removed from a scene.
    void detach() {
        manager.setStateListener(null);
    }

    /// Refreshes available relay nodes and public rooms in the background.
    void refreshDirectory() {
        int seq = directoryRefreshSeq.incrementAndGet();
        roomsStatus.setText(i18n("message.doing"));
        Schedulers.io().execute(() -> {
            List<NodeInfo> nodes = List.of();
            String nodeError = null;
            try {
                nodes = manager.fetchNodes();
            } catch (IOException e) {
                nodeError = e.getMessage();
                LOG.debug("Cannot load LanLink nodes: " + e.getMessage());
            }

            List<RoomInfo> rooms = List.of();
            String roomError = null;
            try {
                rooms = manager.fetchPublicRooms();
            } catch (IOException e) {
                roomError = e.getMessage();
                LOG.debug("Cannot load LanLink public rooms: " + e.getMessage());
            }

            List<NodeInfo> finalNodes = nodes;
            List<RoomInfo> finalRooms = rooms;
            String finalError = roomError != null ? roomError : nodeError;
            Platform.runLater(() -> {
                if (directoryRefreshSeq.get() != seq) {
                    return;
                }
                updateNodeChoices(finalNodes);
                renderPublicRooms(finalRooms, finalError);
            });
        });
    }

    private void updateNodeChoices(List<NodeInfo> nodes) {
        NodeChoice previous = nodeBox.getSelectionModel().getSelectedItem();
        String previousId = previous == null ? null : previous.id();
        nodeBox.getItems().clear();
        nodeBox.getItems().add(NodeChoice.auto());
        NodeChoice toSelect = nodeBox.getItems().get(0);
        for (NodeInfo node : nodes) {
            String suffix = node.requiresLogin() && !manager.isAuthenticated()
                    ? " (" + i18n("xenon.netplay.lanlink.node.login_required") + ")"
                    : "";
            NodeChoice choice = new NodeChoice(node.id(),
                    (node.name().isBlank() ? node.id() : node.name()) + suffix);
            nodeBox.getItems().add(choice);
            if (previousId != null && previousId.equals(node.id())) {
                toSelect = choice;
            }
        }
        nodeBox.getSelectionModel().select(toSelect);
    }

    private void renderPublicRooms(List<RoomInfo> rooms, @Nullable String error) {
        roomsBox.getChildren().clear();
        roomJoinButtons.clear();
        if (error != null && rooms.isEmpty()) {
            roomsStatus.setText(i18n("xenon.netplay.lanlink.rooms.failed", error));
            return;
        }
        if (rooms.isEmpty()) {
            roomsStatus.setText(i18n("xenon.netplay.lanlink.rooms.empty"));
            roomsBox.getChildren().add(new Label(i18n("xenon.netplay.lanlink.rooms.empty")));
            return;
        }
        roomsStatus.setText(i18n("xenon.netplay.lanlink.rooms.count", rooms.size()));
        for (RoomInfo room : rooms) {
            AdvancedListItem item = new AdvancedListItem();
            item.setTitle(room.title());
            StringBuilder subtitle = new StringBuilder();
            subtitle.append(room.code());
            if (!room.owner().isBlank()) {
                subtitle.append("  ·  ").append(room.owner());
            }
            subtitle.append("  ·  ").append(i18n("xenon.netplay.lanlink.players", room.players()));
            if (!room.nodeName().isBlank()) {
                subtitle.append("  ·  ").append(room.nodeName());
            }
            item.setSubtitle(subtitle.toString());

            JFXButton join = FXUtils.newRaisedButton(i18n("xenon.netplay.lanlink.join"));
            join.setDisable(manager.phase() == LanLinkManager.Phase.WORKING);
            join.setOnAction(e -> manager.joinPublicRoom(room));
            roomJoinButtons.add(join);
            item.setRightGraphic(join);
            roomsBox.getChildren().add(item);
        }
    }

    private void refreshState() {
        AuthUser user = manager.authUser();
        if (manager.isAuthenticated()) {
            String name = user == null || user.displayName().isBlank()
                    ? i18n("xenon.netplay.lanlink.account.signed_in")
                    : user.displayName();
            accountLabel.setText(i18n("xenon.netplay.lanlink.account.user", name));
            authButton.setText(i18n("xenon.netplay.lanlink.logout"));
        } else {
            accountLabel.setText(i18n("xenon.netplay.lanlink.account.guest"));
            authButton.setText(i18n("xenon.netplay.lanlink.login"));
        }

        LanLinkManager.Phase phase = manager.phase();
        boolean working = phase == LanLinkManager.Phase.WORKING;
        boolean active = phase == LanLinkManager.Phase.HOSTING
                || phase == LanLinkManager.Phase.GUEST_READY;
        hostButton.setDisable(working);
        joinButton.setDisable(working);
        for (JFXButton btn : roomJoinButtons) {
            btn.setDisable(working);
        }
        leaveButton.setDisable(!active && !working);
        copyCodeButton.setDisable(manager.roomCode().isBlank());
        copyAddrButton.setDisable(preferredCopyAddress().isBlank());
        launchButton.setDisable(!active);

        switch (phase) {
            case IDLE -> {
                statusLabel.setText(i18n("xenon.netplay.lanlink.status.idle"));
                addressLabel.setText("");
            }
            case WORKING -> {
                String detail = manager.statusDetail();
                statusLabel.setText(detail == null || detail.isBlank()
                        ? i18n("message.doing") : detail);
                addressLabel.setText("");
            }
            case HOSTING -> {
                statusLabel.setText(i18n("xenon.netplay.lanlink.status.hosting",
                        manager.roomCode(),
                        manager.nodeName().isBlank() ? "LanLink" : manager.nodeName()));
                addressLabel.setText(i18n("xenon.netplay.lanlink.address.host",
                        manager.publicAddress()));
            }
            case GUEST_READY -> {
                statusLabel.setText(i18n("xenon.netplay.lanlink.status.guest",
                        manager.roomCode()));
                addressLabel.setText(i18n("xenon.netplay.lanlink.address.guest",
                        manager.localAddress(), manager.publicAddress()));
            }
            case ERROR -> {
                String detail = manager.statusDetail();
                statusLabel.setText(i18n("xenon.netplay.lanlink.status.error",
                        detail == null ? "" : detail));
                addressLabel.setText("");
            }
        }
    }

    private String preferredCopyAddress() {
        if (manager.phase() == LanLinkManager.Phase.GUEST_READY && !manager.localAddress().isBlank()) {
            return manager.localAddress();
        }
        return manager.publicAddress();
    }

    private void onAuthAction() {
        if (manager.isAuthenticated()) {
            manager.logout();
            refreshDirectory();
            return;
        }
        openLoginDialog();
    }

    private void openLoginDialog() {
        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setHeading(new Label(i18n("xenon.netplay.lanlink.login.title")));

        TextField userField = new TextField();
        userField.setPromptText(i18n("xenon.netplay.lanlink.login.username"));
        PasswordField passField = new PasswordField();
        passField.setPromptText(i18n("xenon.netplay.lanlink.login.password"));
        Label feedback = new Label();
        feedback.setWrapText(true);
        feedback.setStyle("-fx-text-fill: -monet-error;");

        layout.setBody(new VBox(6,
                new Label(i18n("xenon.netplay.lanlink.login.username")), userField,
                new Label(i18n("xenon.netplay.lanlink.login.password")), passField,
                feedback));

        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(e -> layout.fireEvent(new DialogCloseEvent()));

        JFXButton submit = new JFXButton(i18n("xenon.netplay.lanlink.login"));
        submit.getStyleClass().add("dialog-accept");
        submit.setOnAction(e -> {
            String username = userField.getText() == null ? "" : userField.getText().trim();
            String password = passField.getText() == null ? "" : passField.getText();
            if (username.isEmpty() || password.isEmpty()) {
                feedback.setText(i18n("xenon.netplay.lanlink.login.empty"));
                return;
            }
            submit.setDisable(true);
            feedback.setText(i18n("message.doing"));
            Schedulers.io().execute(() -> {
                try {
                    AuthResult result = manager.login(username, password);
                    Platform.runLater(() -> {
                        if (result.ok()) {
                            layout.fireEvent(new DialogCloseEvent());
                            refreshDirectory();
                        } else {
                            submit.setDisable(false);
                            feedback.setText(i18n("xenon.netplay.lanlink.login.failed", result.message() == null ? "" : result.message()));
                        }
                    });
                } catch (IOException ex) {
                    Platform.runLater(() -> {
                        submit.setDisable(false);
                        feedback.setText(i18n("xenon.netplay.lanlink.login.failed",
                                ex.getMessage() == null ? "" : ex.getMessage()));
                    });
                }
            });
        });

        layout.setActions(cancel, submit);
        Controllers.dialog(layout);
    }

    private record NodeChoice(@Nullable String id, String label) {
        static NodeChoice auto() {
            return new NodeChoice(null, i18n("xenon.netplay.lanlink.node.auto"));
        }

        @Override
        public String toString() {
            return label;
        }
    }
}
