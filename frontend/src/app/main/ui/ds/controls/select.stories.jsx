// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

import * as React from "react";
import Components from "@target/components";
import { userEvent, within, expect } from "storybook/test";

const { Select } = Components;

const variants = ["default", "ghost", "icon-only"];

const options = [
  { id: "option-code", label: "Code" },
  { id: "option-design", label: "Design" },
  { id: "", label: "(Empty)" },
  { id: "option-menu", label: "Menu" },
];

const optionsWithIcons = [
  { id: "option-code", label: "Code", icon: "fill-content" },
  { id: "option-design", label: "Design", icon: "pentool" },
  { id: "", label: "(Empty)" },
  { id: "option-menu", label: "Menu" },
];

export default {
  title: "Controls/Select",
  component: Select,
  argTypes: {
    disabled: { control: "boolean" },
    emptyToEnd: { control: "boolean" },
    variant: {
      control: { type: "select" },
      options: variants,
    },
  },
  args: {
    disabled: false,
    options: options,
    emptyToEnd: false,
    defaultSelected: "option-code",
    variant: variants[0],
  },
  parameters: {
    controls: {
      exclude: ["options", "defaultSelected"],
    },
    docs: {
      story: {
        height: "200px",
      },
    },
  },
  render: ({ ...args }) => <Select {...args} />,
};

export const Default = {};

export const Ghost = {
  args: {
    variant: "ghost",
  },
};

export const WithIcons = {
  args: {
    options: optionsWithIcons,
  },
};

export const EmptyToEnd = {
  args: {
    emptyToEnd: true,
  },
};

export const OnlyWithIcons = {
  args: {
    options: optionsWithIcons,
    variant: variants[2],
  },
};

export const WithPlaceholder = {
  args: {
    placeholder: "Select an option",
    defaultSelected: "",
  },
};

const OptionHoverPreview = (args) => {
  const [hovered, setHovered] = React.useState(null);
  return (
    <div>
      <Select {...args} onOptionHover={setHovered} />
      <p>Hovered option: {hovered ?? "none"}</p>
    </div>
  );
};

export const OptionHover = {
  render: (args) => <OptionHoverPreview {...args} />,
};

export const TestHoverLeavesForDisabledOption = {
  args: {
    options: [
      { id: "option-code", label: "Code" },
      { id: "option-design", label: "Design", disabled: true },
      { id: "option-menu", label: "Menu" },
    ],
    defaultSelected: "option-code",
  },
  render: (args) => <OptionHoverPreview {...args} />,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const body = within(document.body);
    await userEvent.click(canvas.getByRole("combobox"));
    await userEvent.hover(await body.findByRole("option", { name: "Menu" }));
    await expect(canvas.getByText("Hovered option: option-menu")).toBeTruthy();
    // A disabled option is not under the pointer: the preview ends.
    await userEvent.hover(body.getByRole("option", { name: "Design" }));
    await expect(canvas.getByText("Hovered option: none")).toBeTruthy();
  },
};

export const TestOptionTitleTooltip = {
  args: {
    options: [
      { id: "option-code", label: "Code" },
      {
        id: "option-design",
        label: "Design",
        disabled: true,
        dimmed: true,
        title: "Not available in your plan",
      },
      { id: "option-menu", label: "Menu" },
    ],
    defaultSelected: "option-code",
  },
  play: async ({ canvasElement, step }) => {
    const canvas = within(canvasElement);
    const body = within(document.body);
    await userEvent.click(canvas.getByRole("combobox"));
    const option = await body.findByRole("option", { name: "Design" });

    await step("The option has no native title", async () => {
      expect(option).not.toHaveAttribute("title");
    });

    await step("The title is the option's accessible description", async () => {
      expect(option).toHaveAccessibleName("Design");
      expect(option).toHaveAccessibleDescription("Not available in your plan");
    });

    await step("Hovering its label shows the title in a tooltip", async () => {
      await userEvent.hover(within(option).getByText("Design"));
      const tooltip = await body.findByRole("tooltip", {}, { timeout: 2000 });
      expect(tooltip).toHaveTextContent("Not available in your plan");
    });
  },
};
