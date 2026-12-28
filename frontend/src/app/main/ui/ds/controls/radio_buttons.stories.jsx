// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

import * as React from "react";
import Components from "@target/components";

const { RadioButtons } = Components;

const options = [
  { id: "left", label: "Left", value: "left" },
  { id: "center", label: "Center", value: "center" },
  { id: "right", label: "Right", value: "right" },
];

const optionsDisabled = [
  { id: "left", label: "Left", value: "left" },
  { id: "center", label: "Center", value: "center", disabled: true },
  { id: "right", label: "Right", value: "right" },
];

const optionsIcon = [
  { id: "left", label: "Left align", value: "left", icon: "text-align-left" },
  {
    id: "center",
    label: "Center align",
    value: "center",
    icon: "text-align-center",
  },
  {
    id: "right",
    label: "Right align",
    value: "right",
    icon: "text-align-right",
  },
];

// The vertical sizing buttons reuse the horizontal icons turned 90°.
const optionsRotated = [
  {
    id: "fix-height",
    label: "Fix height",
    value: "fix",
    icon: "fixed-width",
    iconClass: "story-rotated",
  },
  {
    id: "fill-height",
    label: "Height 100%",
    value: "fill",
    icon: "fill-content",
    iconClass: "story-rotated",
  },
  { id: "fix-width", label: "Fix width", value: "fix-w", icon: "fixed-width" },
];

export default {
  title: "Controls/Radio Buttons",
  component: RadioButtons,
  argTypes: {
    name: {
      control: { type: "text" },
      description: "Whether the checkbox is checked",
    },
    selected: {
      control: { type: "select" },
      options: ["", "left", "center", "right"],
      description: "Whether the checkbox is checked",
    },
    extended: {
      control: { type: "boolean" },
      description: "Whether the checkbox is checked",
    },
    allowEmpty: {
      control: { type: "boolean" },
      description: "Whether the checkbox is checked",
    },
    disabled: {
      control: { type: "boolean" },
      description: "Whether the checkbox is disabled",
    },
  },
  args: {
    name: "alignment",
    selected: "left",
    extended: false,
    allowEmpty: false,
    options: options,
    disabled: false,
  },
  parameters: {
    controls: {
      exclude: ["options", "on-change"],
      disabled: {
        control: { type: "boolean" },
      },
    },
  },
  render: (args) => {
    const [selected, setSelected] = React.useState(args.selected);

    return (
      <RadioButtons
        {...args}
        selected={selected}
        onChange={(value, event) => {
          setSelected(value);
        }}
      />
    );
  },
};

export const Default = {};

export const WithIcons = {
  args: {
    options: optionsIcon,
  },
};

export const WithOptionDisabled = {
  args: {
    options: optionsDisabled,
  },
};

export const WithIconClass = {
  args: {
    options: optionsRotated,
    selected: "fix",
  },
  decorators: [
    (Story) => (
      <>
        <style>{".story-rotated { transform: rotate(90deg); }"}</style>
        <Story />
      </>
    ),
  ],
};
