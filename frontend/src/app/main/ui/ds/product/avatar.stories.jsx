import * as React from "react";
import Components from "@target/components";
import { userEvent, within, expect } from "storybook/test";

const { Avatar } = Components;

export default {
  title: "Product/Avatar",
  component: Avatar,
  argTypes: {
    name: {
      control: { type: "text" },
    },
    url: {
      control: { type: "text" },
    },
    variant: {
      options: ["S", "M", "L"],
      control: { type: "select" },
    },
    selected: {
      control: { type: "boolean" },
    },
  },
  args: {
    name: "Ada Lovelace",
    url: "/images/avatar-blue.jpg",
    variant: "S",
    selected: false,
  },
  render: ({ name, url, ...args }) => {
    const profile = {
      id: "00000000-0000-0000-0000-000000000000",
      fullname: name,
    };
    if (url) {
      profile.photoUrl = url;
    }

    return <Avatar profile={profile} {...args} />;
  },
};

export const Default = {};

export const NoURL = {
  args: {
    url: null,
  },
};

export const Small = {
  args: {
    variant: "S",
  },
};

export const Medium = {
  args: {
    variant: "M",
  },
};

export const Large = {
  args: {
    variant: "L",
  },
};

export const Selected = {
  args: {
    selected: true,
  },
};

export const TestNameTooltip = {
  play: async ({ canvasElement, step }) => {
    const canvas = within(canvasElement);
    const image = canvas.getByRole("img", { name: "Ada Lovelace" });

    await step("The avatar has no native title", async () => {
      expect(canvasElement.querySelector("[title]")).toBeNull();
    });

    await step("Hovering the avatar shows the name in a tooltip", async () => {
      await userEvent.hover(image);
      const tooltip = await within(document.body).findByRole(
        "tooltip",
        {},
        { timeout: 2000 },
      );
      expect(tooltip).toHaveTextContent("Ada Lovelace");
    });
  },
};
