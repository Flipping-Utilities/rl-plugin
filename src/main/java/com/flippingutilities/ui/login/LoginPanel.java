package com.flippingutilities.ui.login;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.Icons;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.DynamicGridLayout;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import java.awt.*;
import java.time.Instant;

public class LoginPanel extends JPanel {
    FlippingPlugin plugin;
    Runnable onViewChange;
    public boolean showingLoggedInView;
    Instant timeOfLastSuccessfulRequest;
    boolean errorWhenSendingSlotRequest;
    boolean notSendingRequestDueToNoChange;
    LoggedInPanel loggedInPanel;
    /**
     * Refreshes the slot sending health text. A swing timer runs on the EDT, so it needs no thread of its own
     * and can be stopped when the plugin shuts down.
     */
    private final Timer healthTimer = new Timer(1000, e -> checkHealth());
    /** The osrs.cloud login, always shown above the legacy token login (both can be connected at once). */
    private SiteLoginPanel siteLoginPanel;
    /** Holds the legacy token login (logged out form or status), which is swapped on login/logout. */
    private final JPanel legacyContent = new JPanel();

    public LoginPanel(FlippingPlugin plugin) {
        super(new BorderLayout());
        this.plugin = plugin;
        if (plugin.getOsrsCloud() != null) {
            siteLoginPanel = new SiteLoginPanel(plugin.getOsrsCloud(), plugin);
            add(siteLoginPanel, BorderLayout.NORTH);
        }
        JPanel legacy = new JPanel(new BorderLayout());
        JLabel legacyTitle = new JLabel("Flopper Discord bot token (legacy)", JLabel.CENTER);
        legacyTitle.setFont(new Font("Whitney", Font.BOLD, 12));
        legacyTitle.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
        legacyTitle.setBorder(new EmptyBorder(8, 0, 0, 0));
        legacy.add(legacyTitle, BorderLayout.NORTH);
        legacy.add(legacyContent, BorderLayout.CENTER);
        add(legacy, BorderLayout.CENTER);
        this.loggedInPanel = new LoggedInPanel(plugin, this::showLoggedOutView);
        plugin.getApiAuthHandler().subscribeToLogin(this::showLoggedInView);
        plugin.getApiAuthHandler().subscribeToError((hasError) -> {
            if (hasError) {
                loggedInPanel.showLoginError();
            }
        });

        legacyContent.add(createLoggedOutPanel());
        healthTimer.setInitialDelay(5000);
        healthTimer.start();
    }

    /**
     * Stops the health polling so that a disabled plugin does not keep a timer referencing it.
     */
    public void dispose() {
        healthTimer.stop();
        if (siteLoginPanel != null) {
            siteLoginPanel.dispose();
        }
    }

    boolean isHealthPollingActive() {
        return healthTimer.isRunning();
    }

    public void addOnViewChange(Runnable r) {
        this.onViewChange = r;
    }

    private void checkHealth() {
        if (!showingLoggedInView) {
            return;
        }
        if (plugin.getCurrentlyLoggedInAccount() == null) {
            timeOfLastSuccessfulRequest = null;
            loggedInPanel.setSlotFeatureHealthText("Inactive (not logged in)");
        } else if (!plugin.getApiAuthHandler().canCommunicateWithApi(plugin.getCurrentlyLoggedInAccount())) {
            loggedInPanel.setSlotFeatureHealthText("Inactive (not registered yet)");
        } else if (timeOfLastSuccessfulRequest == null) {
            loggedInPanel.setSlotFeatureHealthText("Active (starting up)");
        } else if (notSendingRequestDueToNoChange) {
            loggedInPanel.setSlotFeatureHealthText("Active (no slot change detected)");
        } else if (errorWhenSendingSlotRequest) {
            loggedInPanel.setSlotFeatureHealthText("Inactive (error on slot update)");
        } else {
            long diff = Instant.now().getEpochSecond() - timeOfLastSuccessfulRequest.getEpochSecond();
            loggedInPanel.setSlotFeatureHealthText(String.format("Active (%ds since last update)", diff));
        }
    }

    /**
     * Told about every slot sender run (0: nothing changed, 1: sent, 2: failed). Called from the slot sender thread and
     * http callback threads; the fields it sets are read by the health timer on the EDT, so it hops there.
     */
    public void onSlotRequest(int success) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> onSlotRequest(success));
            return;
        }
        if (success == 0) {
            notSendingRequestDueToNoChange = true;
        } else if (success == 1) {
            timeOfLastSuccessfulRequest = Instant.now();
            errorWhenSendingSlotRequest = false;
            notSendingRequestDueToNoChange = false;
        } else {
            errorWhenSendingSlotRequest = true;
            notSendingRequestDueToNoChange = false;
        }
    }

    public void showLoggedInView() {
        SwingUtilities.invokeLater(() -> {
            legacyContent.removeAll();
            legacyContent.add(loggedInPanel);
            loggedInPanel.showApiFeaturesHealth();
            revalidate();
            repaint();
            if (this.onViewChange != null) {
                this.onViewChange.run();
            }
            showingLoggedInView = true;
        });
    }

    public void showLoggedOutView() {
        SwingUtilities.invokeLater(() -> {
            showingLoggedInView = false;
            legacyContent.removeAll();
            legacyContent.add(createLoggedOutPanel());
            revalidate();
            repaint();
            if (this.onViewChange != null) {
                this.onViewChange.run();
            }
        });
    }

    private JPanel createLoggedOutPanel() {
        JPanel loggedOutPanel = new JPanel(new BorderLayout());
        loggedOutPanel.setBackground(ColorScheme.DARK_GRAY_COLOR);
        loggedOutPanel.setBorder(new EmptyBorder(20, 40, 20, 25));

        loggedOutPanel.add(createFeaturesPanel(), BorderLayout.WEST);
        loggedOutPanel.add(createTokenPanel(), BorderLayout.CENTER);
        loggedOutPanel.add(createLoginInstructionsPanel(), BorderLayout.EAST);
        return loggedOutPanel;
    }

    private JPanel createFeaturesPanel() {
        JPanel featuresPanel = new JPanel(new BorderLayout());
        featuresPanel.setBorder(new EmptyBorder(0, 0, 0, 20));

        JLabel flashIcon = new JLabel(Icons.FLASH, JLabel.CENTER);

        JLabel headingText = new JLabel("<html>LOGIN TO...</html>");
        headingText.setFont(new Font("Whitney", Font.BOLD, 14));
        headingText.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        headingText.setBorder(new EmptyBorder(0, 0, 4, 0));

        JPanel featuresListPanel = new JPanel(new DynamicGridLayout(4, 0, 0, 0));

        JPanel firstFeaturePanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JLabel firstFeatureDesc = new JLabel(String.format("<html><div WIDTH=%d>%s</div></html>", 180, "Get discord DMs when offers complete or you are undercut, even when logged out of rs!"));
        firstFeatureDesc.setFont(new Font("Whitney", Font.PLAIN, 12));
        firstFeatureDesc.setForeground(CustomColors.SOFT_ALCH);
        firstFeaturePanel.add(firstFeatureDesc);

        JPanel secondFeaturePanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JLabel secondFeatureDesc = new JLabel(String.format("<html><div WIDTH=%d>%s</div></html>", 180, "View the current state of your offers on discord!"));
        secondFeatureDesc.setFont(new Font("Whitney", Font.PLAIN, 12));
        secondFeatureDesc.setForeground(CustomColors.SOFT_ALCH);
        secondFeaturePanel.add(secondFeatureDesc);

        JLabel bottomText = new JLabel("<html>More features are in development!</html>");
        bottomText.setFont(new Font("Whitney", Font.BOLD + Font.ITALIC, 10));
        bottomText.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        bottomText.setBorder(new EmptyBorder(25, 0, 0, 0));

        featuresListPanel.add(headingText);
        featuresListPanel.add(firstFeaturePanel);
        featuresListPanel.add(secondFeaturePanel);
        featuresListPanel.add(bottomText);

        featuresPanel.add(flashIcon, BorderLayout.NORTH);
        featuresPanel.add(featuresListPanel, BorderLayout.SOUTH);

        return featuresPanel;
    }

    private JPanel createLoginInstructionsPanel() {
        JPanel instructionsPanel = new JPanel(new BorderLayout());
        instructionsPanel.setBorder(new EmptyBorder(0, 20, 0, 0));

        JLabel keyIcon = new JLabel(Icons.KEY, JLabel.CENTER);

        JLabel headingText = new JLabel("<html>GETTING A TOKEN</html>");
        headingText.setFont(new Font("Whitney", Font.BOLD, 14));
        headingText.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        headingText.setBorder(new EmptyBorder(0, 0, 7, 0));

        JPanel firstStepPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JLabel firstStepNumber = new JLabel("<html>1. </html>");
        firstStepNumber.setFont(new Font("Whitney", Font.BOLD, 14));
        firstStepNumber.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        JLabel firstStepDesc = new JLabel("Join our discord", JLabel.LEFT);
        firstStepDesc.setFont(new Font("Whitney", Font.PLAIN, 12));
        firstStepDesc.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        firstStepPanel.add(firstStepNumber);
        firstStepPanel.add(firstStepDesc);
        firstStepPanel.add(UIUtilities.createIcon(Icons.DISCORD_CHEESE, Icons.DISCORD_ICON_ON, "https://discord.gg/GDqVgMH26s", "Click to go to Flipping Utilities discord!"));

        JPanel secondStepPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JLabel secondStepDesc = new JLabel("Type /login in the bot channel");
        secondStepDesc.setFont(new Font("Whitney", Font.PLAIN, 12));
        secondStepDesc.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        JLabel secondStepNumber = new JLabel("<html>2. </html>");
        secondStepNumber.setFont(new Font("Whitney", Font.BOLD, 14));
        secondStepNumber.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        secondStepPanel.add(secondStepNumber);
        secondStepPanel.add(secondStepDesc);

        JPanel thirdStepPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JLabel thirdStepNumber = new JLabel("<html>3. </html>");
        thirdStepNumber.setFont(new Font("Whitney", Font.BOLD, 14));
        thirdStepNumber.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        JLabel thirdStepDesc = new JLabel("Enter the token here");
        thirdStepDesc.setFont(new Font("Whitney", Font.PLAIN, 12));
        thirdStepDesc.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        thirdStepPanel.add(thirdStepNumber);
        thirdStepPanel.add(thirdStepDesc);

        JLabel bottomText = new JLabel("<html>You will only have to do this once</html>");
        bottomText.setFont(new Font("Whitney", Font.BOLD + Font.ITALIC, 10));
        bottomText.setForeground(ColorScheme.GRAND_EXCHANGE_ALCH);
        bottomText.setBorder(new EmptyBorder(33, 0, 0, 0));

        JPanel stepsPanel = new JPanel(new DynamicGridLayout(5, 0, 0, 0));
        stepsPanel.add(headingText);
        stepsPanel.add(firstStepPanel);
        stepsPanel.add(secondStepPanel);
        stepsPanel.add(thirdStepPanel);
        stepsPanel.add(bottomText);

        instructionsPanel.add(keyIcon, BorderLayout.NORTH);
        instructionsPanel.add(stepsPanel, BorderLayout.SOUTH);

        return instructionsPanel;
    }

    private JPanel createTokenPanel() {
        JPanel tokenPanel = new JPanel(new BorderLayout());
        tokenPanel.setBackground(ColorScheme.DARK_GRAY_COLOR);
        tokenPanel.setBorder(new CompoundBorder(
                new MatteBorder(0, 1, 0, 1, ColorScheme.MEDIUM_GRAY_COLOR),
                new EmptyBorder(0, 30, 0, 30)
        ));

        JPanel header = new JPanel();
        header.setForeground(CustomColors.CHEESE);
        JLabel fuIcon = new JLabel(Icons.FU_ICON, JLabel.CENTER);
        header.add(fuIcon);

        TokenLoginForm form = new TokenLoginForm(
                () -> JOptionPane.showOptionDialog(
                        tokenPanel,
                        "Logging into flipping utilities will submit GE transactions and your IP address\n" +
                                "to flipping utilities, a 3rd party not controlled or verified by the RuneLite developers",
                        "Are you sure?", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE,
                        null, new String[]{"Yes", "No"}, "No") == JOptionPane.YES_OPTION,
                token -> plugin.getApiAuthHandler().loginWithToken(token));
        tokenPanel.add(header, BorderLayout.NORTH);
        tokenPanel.add(form, BorderLayout.CENTER);

        return tokenPanel;
    }
}
